// This tab's unlocked offline copy: the only holder of its key, what the pages show of it, when it
// locks, and when it syncs. A sync needs the key, so it runs only while the copy is unlocked here.

import { useSyncExternalStore } from 'react'
import { api } from './api.ts'
import { connect, sessionNow } from './offlineRemote.ts'
import { currentInstallation, devicesPath, findDevice, forgetInstallation, SYNC_LOCK, type Devices } from './deviceMirrors.ts'
import { browserDisk } from './offlineDisk.ts'
import { protectStorage } from './offlineKept.ts'
import { channelName, installReader, lockOtherReaders, readerInstalled, type Signal } from './offlineShell.ts'
import { DamagedError, LockedError, openCopy, readEncrypted, type Catalog, type Entry, type OpenCopy } from './offlineStore.ts'
import { SyncError, synchronize, type Problem, type Progress } from './offlineSync.ts'
import { secretFor } from './offlineTest.ts'
import { shareKey, sharedAbout, sharedContent } from './shareKey.ts'
import type { SealedFile } from './shared.ts'
import { passkeySecret } from './webauthn.ts'

const MINUTE = 60_000
const IDLE = 5 * MINUTE
/** How often an unlocked copy asks the server while the page is in view. */
const EVERY = 10 * MINUTE

export type OfflineState = {
  /** What is unlocked here, or null. */
  catalog: Catalog | null
  syncing: boolean
  progress: Progress | null
  /** Why the last sync did not finish. */
  problem: { kind: Problem | 'other'; message: string } | null
  /** Whether the browser promised to keep the documents, once it was asked. */
  kept?: boolean
}

let state: OfflineState = { catalog: null, syncing: false, progress: null, problem: null }
let copy: OpenCopy | null = null
/** Out of sight, while a sync still needs the key: it locks when that ends. */
let hidden = false
let running: { stop: AbortController; done: Promise<void> } | null = null
let used = 0
let failures = 0
let idleTimer: ReturnType<typeof setTimeout> | undefined
let syncTimer: ReturnType<typeof setTimeout> | undefined
/** Counts locks: what began before one shows nothing after it. */
let epoch = 0

const listeners = new Set<() => void>()

function update(change: Partial<OfflineState>) {
  state = { ...state, ...change }
  listeners.forEach((listener) => listener())
}

const show = () => update({ catalog: copy && !hidden ? copy.catalog : null })

export function useOffline(): OfflineState {
  return useSyncExternalStore(
    (listener) => {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    () => state,
  )
}

/** Drops the key and stops the sync here, and in the other tabs unless they said it. */
export function lockCopy(tell = true) {
  epoch++
  running?.stop.abort(new LockedError())
  copy?.close()
  copy = null
  hidden = false
  clearTimeout(idleTimer)
  clearTimeout(syncTimer)
  update({ catalog: null, progress: null })
  if (tell) lockOtherReaders()
}

/** Shows [opened] in this tab and brings it up to date. */
export async function adopt(opened: OpenCopy) {
  listen()
  if (copy !== opened) {
    const before = running
    lockCopy(false)
    const start = epoch
    await before?.done
    // Locked again meanwhile, here or in another tab.
    if (epoch !== start) return opened.close()
    copy = opened
  }
  hidden = false
  touch()
  update({ catalog: opened.catalog, problem: null })
  // The browser may say yes later than at the setup: once the app is installed, or used more.
  void protectStorage().then((kept) => update({ kept }))
  // From now on this device can take shared files again, encrypted.
  shareKey(opened).catch(() => undefined)
  void sync()
}

export async function unlockCopy() {
  const start = epoch
  const head = await browserDisk.head()
  if (!head) throw new Error('Nothing is stored on this device.')
  const opened = await openCopy(browserDisk, location.origin, await secretFor(head))
  if (epoch !== start) return opened.close()
  if (copy && hidden) {
    // The sync that runs has the key already; the passkey only had to show that this is the owner.
    opened.close()
    hidden = false
    touch()
    show()
  } else await adopt(opened)
}

function touch() {
  used = Date.now()
  clearTimeout(idleTimer)
  idleTimer = setTimeout(checkIdle, IDLE)
}

function checkIdle() {
  if (!copy) return
  const left = used + IDLE - Date.now()
  clearTimeout(idleTimer)
  if (left > 0) idleTimer = setTimeout(checkIdle, left)
  else if (running) {
    hidden = true
    show()
  } else lockCopy(false)
}

let listening = false

function listen() {
  if (listening) return
  listening = true
  for (const name of ['keydown', 'pointerdown', 'wheel', 'touchmove', 'scroll']) {
    window.addEventListener(name, () => {
      // A long sleep first locks: the touch that wakes the page is not use of it.
      if (!copy || hidden) return
      if (Date.now() - used >= IDLE) checkIdle()
      else if (Date.now() - used > 5000) touch()
    }, { passive: true, capture: true })
  }
  window.addEventListener('pagehide', () => lockCopy(false))
  window.addEventListener('online', () => void sync())
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState !== 'visible') return
    checkIdle()
    // Coming back is no reason to ask every few seconds.
    if (copy && Date.now() - last > MINUTE) void sync()
  })
  new BroadcastChannel(channelName).onmessage = (event: MessageEvent<Signal>) => {
    if (event.data === 'lock' || event.data === 'forgotten') lockCopy(false)
    if (event.data === 'catalog' && copy && !running) copy.reload().then(show, () => lockCopy(false))
  }
}

let last = 0

function schedule(delay: number) {
  clearTimeout(syncTimer)
  syncTimer = setTimeout(() => {
    if (document.visibilityState === 'visible') void sync()
  }, delay)
}

/** Syncs now, unless a sync runs already. It never throws: how it ended is in the state. */
export async function sync() {
  if (!copy || running) return
  const own = copy
  const stop = new AbortController()
  let finish = () => {}
  running = { stop, done: new Promise((resolve) => { finish = resolve }) }
  update({ syncing: true, progress: null })
  let problem: OfflineState['problem'] = null
  let connected = false
  let shown = 0
  const awake = await navigator.wakeLock?.request('screen').catch(() => undefined)
  try {
    await navigator.locks.request(SYNC_LOCK, { ifAvailable: true }, async (lock) => {
      if (!lock) throw new SyncError('busy', 'Another tab is syncing.')
      const local = await currentInstallation()
      if (local?.id !== own.id) throw new SyncError('unknown', 'This device is not registered anymore.')
      // Another tab may have synced since this one read the catalog.
      await own.reload()
      stop.signal.throwIfAborted()
      const remote = await connect(local, stop.signal)
      connected = true
      // First, so that what was fetched also opens without a connection.
      if (!(await readerInstalled())) await installReader()
      await synchronize(own, remote, {
        signal: stop.signal,
        report: (progress) => {
          if (copy !== own) return
          // What the selection excludes leaves the page before the first file comes.
          const catalog = hidden ? null : own.catalog
          if (catalog === state.catalog && Date.now() - shown < 200) return
          shown = Date.now()
          update({ progress, catalog })
        },
        free: async () => {
          const { quota, usage } = await navigator.storage.estimate()
          return quota === undefined || usage === undefined ? undefined : quota - usage
        },
      })
    })
  } catch (e) {
    if (!(e instanceof LockedError)) problem = e instanceof SyncError ? { kind: e.problem, message: e.message } : { kind: 'other', message: e instanceof Error ? e.message : String(e) }
  }
  void awake?.release().catch(() => undefined)
  running = null
  last = Date.now()
  finish()
  if (problem?.kind === 'retired') {
    await forgetInstallation(own.id).catch(() => undefined)
    update({ syncing: false, progress: null, problem })
    return
  }
  // The session ended while this ran: whoever is here signs in again first.
  if (problem?.kind === 'signedOut' && connected && copy === own) {
    lockCopy()
    update({ syncing: false, problem })
    return
  }
  // Another copy took this one's place, or the tab was locked: there is nothing more to show of it.
  if (copy !== own) return update({ syncing: false, progress: null })
  if (own.catalog.generation) lockOtherReaders('catalog')
  update({ syncing: false, progress: null, problem })
  if (hidden || own.closed) return lockCopy(false)
  show()
  failures = problem ? failures + 1 : 0
  if (problem?.kind === 'signedOut' || problem?.kind === 'unknown') return
  schedule(problem ? Math.min(EVERY, MINUTE * 2 ** (failures - 1)) : EVERY)
}

/**
 * The document's file from memory-only plaintext, or an error that says what to do. An encrypted
 * document asks for the passkey each time.
 */
export async function readFile(entry: Entry): Promise<Uint8Array> {
  const own = copy
  if (!own || !entry.file) throw new LockedError()
  try {
    return await (entry.encrypted ? readEncrypted(own, entry.file, passkeySecret) : own.read(entry.file))
  } catch (e) {
    if (e instanceof DamagedError && !own.closed) await setAside(own, entry)
    throw e
  }
}

/** What the encrypted shared files are called, with the unlocked copy; null for one that does not open. */
export async function nameShared(files: SealedFile[]) {
  const own = copy
  if (!own) throw new LockedError()
  const key = await shareKey(own)
  return Promise.all(files.map((file) => sharedAbout(key, location.origin, file).catch(() => null)))
}

/** An encrypted shared file, decrypted in memory for its way into the inbox. */
export async function readShared(file: SealedFile) {
  const own = copy
  if (!own) throw new LockedError()
  return sharedContent(await shareKey(own), location.origin, file)
}

/** A damaged file leaves the catalog, so that the next sync fetches it again. */
async function setAside(own: OpenCopy, entry: Entry) {
  await navigator.locks.request(SYNC_LOCK, { ifAvailable: true }, async (lock) => {
    if (!lock) return
    await own.reload()
    const documents = own.catalog.documents.map((d) => (d.file?.object === entry.file?.object ? { ...d, file: undefined } : d))
    await own.commit({ ...own.catalog, documents, complete: false })
  }).catch(() => undefined)
  if (copy === own) {
    show()
    void sync()
  }
}

/**
 * Removes the documents and the registration from this browser, then ends the registration on the
 * server. False when the server could not be told: the device still stands in its list.
 */
export async function removeDevice(): Promise<boolean> {
  const local = await currentInstallation()
  if (!local) return true
  lockCopy()
  await forgetInstallation(local.id)
  try {
    if (!(await sessionNow(AbortSignal.timeout(8000))).signedIn) return false
    const device = findDevice(local, await api.get<Devices>(devicesPath))
    if (device && !device.retired) await api.post(`${devicesPath}/${device.id}/retire`, { version: device.version })
    return true
  } catch {
    return false
  }
}
