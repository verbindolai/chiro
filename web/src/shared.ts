// Files another app shared with chiro on this device. The service worker (public/sw.js) keeps them in
// this browser's IndexedDB when the share arrives and opens SHARE_PATH, where the signed-in owner adds
// them to the inbox or discards them. They leave this browser only into chiro's inbox, through the
// owner's own upload. On a device with offline documents they wait encrypted (shareKey.ts), and the
// page the share opens also gets them from the worker's memory, so it needs no unlocking. The names
// below are the service worker's too.

const DB_NAME = 'chiro-shared'
const STORE = 'files'
const TEST = 'offline-test'

/** The share target's address (manifest.webmanifest) and the page that lists what waits. */
export const SHARE_PATH = '/inbox/shared'

/** A file waiting in this browser: as it was shared, and when. */
export type SharedFile = { id: string; name: string; type: string; size: number; added: number; file: Blob }

/** … and as it waits on a device with offline documents: encrypted, with its name, for the share key [key]. */
export type SealedFile = { id: string; added: number; sealed: { key: string; publicKey: ArrayBuffer; about: ArrayBuffer; content: Blob } }

/**
 * A file just shared with a device that holds offline documents, as this page has it in memory: with a
 * connection it needs no unlocking. [stored]: it also waits encrypted, should this page go first.
 */
export type PassingFile = SharedFile & { stored: boolean }

/** The key shared files are encrypted for. The private half is wrapped: only the unlocked offline copy uses it. */
export type ShareKey = { id: string; publicKey: ArrayBuffer; iv: Uint8Array<ArrayBuffer>; wrapped: ArrayBuffer }

/** Why a database did not open: the browser's own error, and what usually helps. */
export function storageError(error: DOMException | null) {
  const exact = error ? `${error.name}: ${error.message}` : 'the browser gave no reason'
  return new Error(`The browser could not open chiro’s storage on this device (${exact}). Close chiro completely and open it again. If that does not help, restart the device.`, { cause: error })
}

/** The database, or null in a browser without IndexedDB (some private windows). */
function open(): Promise<IDBDatabase | null> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(null)
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 2)
    request.onupgradeneeded = (event) => {
      if (event.oldVersion < 1) request.result.createObjectStore(STORE, { keyPath: 'id' })
      request.result.createObjectStore(TEST)
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(storageError(request.error))
  })
}

async function withStore<T>(mode: IDBTransactionMode, fn: (store: IDBObjectStore) => IDBRequest<T> | null): Promise<T | null> {
  const db = await open()
  if (!db) return null
  try {
    return await new Promise<T | null>((resolve, reject) => {
      const tx = db.transaction(STORE, mode)
      const request = fn(tx.objectStore(STORE))
      tx.oncomplete = () => resolve(request ? request.result : null)
      tx.onerror = () => reject(tx.error ?? new Error('This browser’s storage refused.'))
      tx.onabort = () => reject(tx.error ?? new Error('This browser’s storage refused.'))
    })
  } finally {
    db.close()
  }
}

let passing: Promise<PassingFile[]> = Promise.resolve([])

/** Takes what the service worker holds in memory. At the page's start: a sign-in may outlast the worker. */
export function takeShared() {
  const worker = navigator.serviceWorker?.controller
  if (!worker) return
  passing = new Promise((resolve) => {
    const { port1, port2 } = new MessageChannel()
    port1.onmessage = (event: MessageEvent<PassingFile[]>) => resolve(event.data)
    setTimeout(() => resolve([]), 3000)
    worker.postMessage('take-shared', [port2])
  })
}

/** What waits: a file in memory stands for its encrypted copy, and is gone once that is (another tab added it). */
export function mergeShared(stored: (SharedFile | SealedFile)[], memory: PassingFile[]): (SharedFile | SealedFile)[] {
  const ids = new Set(stored.map((f) => f.id))
  const open = new Map(memory.filter((f) => !f.stored || ids.has(f.id)).map((f) => [f.id, f]))
  return [...stored.filter((f) => !open.has(f.id)), ...open.values()].sort((a, b) => a.added - b.added)
}

/** What waits, the oldest first. */
export async function sharedFiles(): Promise<(SharedFile | SealedFile)[]> {
  const memory = await passing
  return mergeShared((await withStore('readonly', (store) => store.getAll() as IDBRequest<(SharedFile | SealedFile)[]>)) ?? [], memory)
}

/** Setup needs a definite answer. Do not treat a failed read as an empty queue. */
export async function hasPendingShares(): Promise<boolean> {
  const count = await withStore<number>('readonly', (store) => store.count())
  if (count === null) throw new Error('Cannot check this browser’s pending shares.')
  return count > 0
}

/** How many files wait; 0 where nothing can. */
export async function countShared(): Promise<number> {
  try {
    const memory = (await passing).filter((f) => !f.stored).length
    return memory + ((await withStore<number>('readonly', (store) => store.count())) ?? 0)
  } catch {
    return 0
  }
}

/** Removes [ids] from this browser. */
export async function forget(ids: string[]): Promise<void> {
  const memory = await passing
  passing = Promise.resolve(memory.filter((f) => !ids.includes(f.id)))
  await withStore('readwrite', (store) => {
    for (const id of ids) store.delete(id)
    return null
  })
}

/** The types chiro takes into its inbox (the server's list), and the one for each shared MIME type. */
const TAKEN = ['pdf', 'png', 'jpg', 'jpeg', 'heic', 'heif', 'webp', 'tif', 'tiff', 'gif', 'txt', 'md']
const BY_TYPE: Record<string, string> = {
  'application/pdf': 'pdf',
  'image/jpeg': 'jpg',
  'image/png': 'png',
  'image/heic': 'heic',
  'image/heif': 'heif',
  'image/webp': 'webp',
  'image/tiff': 'tif',
  'image/gif': 'gif',
}

/** The longest name the inbox takes. */
const MAX_NAME = 200

/**
 * The name a shared file goes into the inbox with: its own, with the extension of its type when it
 * has none chiro takes (a scanner app may share "Scan 4 Dec" as a PDF). Folders and leading dots go,
 * since the inbox takes neither, and a name too long for it is shortened before its extension.
 */
export function uploadName(name: string, type: string): string {
  const own = (name.split(/[\\/]/).pop() ?? '').replace(/^[\s.]+/, '').trim()
  const dot = own.lastIndexOf('.')
  const ext = dot > 0 ? own.slice(dot + 1).toLowerCase() : ''
  const kept = own !== '' && TAKEN.includes(ext)
  const base = kept ? own.slice(0, dot) : own || 'Shared file'
  const suffix = kept ? own.slice(dot) : BY_TYPE[type.toLowerCase()] ? `.${BY_TYPE[type.toLowerCase()]}` : ''
  return `${base.slice(0, MAX_NAME - suffix.length).trim()}${suffix}`
}

export function registerWorker() {
  return navigator.serviceWorker.register('/sw.js', { scope: '/', updateViaCache: 'none' })
}

/** Registers the service worker that receives shares. Nothing where the browser has none or refuses. */
export function registerShareTarget() {
  if (!('serviceWorker' in navigator) || !window.isSecureContext) return
  window.addEventListener('load', () => {
    registerWorker().catch(() => undefined)
  })
}

// Separate slots let a sample be removed without deleting a device registration.
const SAMPLE = 1
const INSTALLATION = 2
const SHARE_KEY = 3

export function installation<T>(change?: { add: T } | { update: T }) {
  return offlineRecord<T>(INSTALLATION, change)
}

export function testRecord<T>(change?: { add: T } | 'remove') {
  return offlineRecord<T>(SAMPLE, change)
}

export function shareKeyRecord() {
  return offlineRecord<ShareKey>(SHARE_KEY)
}

/** Makes [key] the one new shares are encrypted for. What waits for another key can never be opened again, and goes. */
export async function replaceShareKey(key: ShareKey): Promise<void> {
  await dropSealed((store) => store.put(key, SHARE_KEY), true)
}

/** With the device's registration go its share key and the files only that key opens. */
export async function removeInstallation(): Promise<void> {
  await dropSealed((store) => {
    store.delete(INSTALLATION)
    store.delete(SHARE_KEY)
  })
}

async function dropSealed(change: (records: IDBObjectStore) => void, installed = false): Promise<void> {
  const db = await open()
  if (!db) throw new Error('This browser has no local database.')
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction([STORE, TEST], 'readwrite')
      const registered = tx.objectStore(TEST).count(INSTALLATION)
      registered.onsuccess = () => {
        // A tab that was still opening the copy while another one removed it leaves nothing behind.
        if (installed && registered.result === 0) return tx.abort()
        change(tx.objectStore(TEST))
        const files = tx.objectStore(STORE).openCursor()
        files.onsuccess = () => {
          if (!files.result) return
          if ('sealed' in files.result.value) files.result.delete()
          files.result.continue()
        }
      }
      tx.oncomplete = () => resolve()
      tx.onabort = () => reject(tx.error ?? new Error('The local database refused the change.'))
    })
  } finally {
    db.close()
  }
}

/** The worker checks both slots before committing a shared file. */
async function offlineRecord<T>(slot: number, change?: { add: T } | { update: T } | 'remove'): Promise<T | undefined> {
  const db = await open()
  if (!db) throw new Error('This browser has no local database.')
  try {
    return await new Promise<T | undefined>((resolve, reject) => {
      const tx = db.transaction([STORE, TEST], change ? 'readwrite' : 'readonly')
      const records = tx.objectStore(TEST)
      const current = records.get(slot)
      if (change === 'remove') records.delete(slot)
      else if (change && 'update' in change) records.put(change.update, slot)
      else if (change) {
        const waiting = tx.objectStore(STORE).count()
        waiting.onsuccess = () => {
          if (waiting.result > 0) {
            reject(new Error('Add or discard pending shares in the Inbox first.'))
          } else if (current.result) {
            reject(new Error('Already set up in another tab. Reload and check this device.'))
          } else records.add(change.add, slot)
        }
      }
      tx.oncomplete = () => resolve(current.result)
      tx.onabort = () => reject(tx.error ?? new Error('The local database refused the change.'))
    })
  } finally {
    db.close()
  }
}
