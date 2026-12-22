// Brings a device's offline copy in step with its selection on the server: first what the copy may
// no longer hold goes, then the missing files come, each checked, and only a copy that was compared
// with the server once more at the end counts as complete. An interruption anywhere leaves a copy
// that opens, and the next sync goes on from it.

import { LockedError, type Catalog, type Entry, type OfflineDocument, type OpenCopy, type StoredFile, type VaultKey } from './offlineStore.ts'
import { Sha256 } from './sha256.ts'
import type { Scope } from './deviceMirrors.ts'

export type Manifest = {
  generation: string
  vault: string
  version: number
  scope: Scope
  tiers: { id: string; name: string }[]
  unavailable: number
  documents: OfflineDocument[]
  key?: VaultKey | null
}

/** The server, as an installation that proved itself sees it. */
export interface Remote {
  /** The selection now, or that it is still [known]. */
  manifest(known?: string): Promise<Manifest | { generation: string; unchanged: true }>
  file(document: OfflineDocument, signal: AbortSignal): Promise<ReadableStream<Uint8Array>>
  acknowledge(generation: string): Promise<void>
}

/**
 * Why a sync ended early. `unreachable`: the server does not answer; `signedOut`: it wants a
 * sign-in; `retired`, `unknown`: it takes nothing from this registration any more, or does not have
 * it; `changed`: this answer is out of date; `refused`: it cannot tell the selection now;
 * `space`: this device is full; `busy`: another tab syncs.
 */
export type Problem = 'unreachable' | 'signedOut' | 'retired' | 'unknown' | 'changed' | 'refused' | 'space' | 'busy'

export class SyncError extends Error {
  readonly problem: Problem

  constructor(problem: Problem, message: string) {
    super(message)
    this.problem = problem
  }
}

export type Progress = { files: number; of: number; bytes: number; ofBytes: number }

const ROUNDS = 4
const AT_ONCE = 3
/** Finished files wait this long for the next record of the catalog, at most this many. */
const BATCH = 8
const BATCH_MS = 3000

export async function synchronize(
  copy: OpenCopy,
  remote: Remote,
  options: { signal: AbortSignal; report?: (progress: Progress) => void; free?: () => Promise<number | undefined>; now?: () => string },
): Promise<void> {
  const { signal, report, free, now = () => new Date().toISOString() } = options
  for (let round = 0; round < ROUNDS; round++) {
    signal.throwIfAborted()
    const answer = await remote.manifest(copy.catalog.generation || undefined)
    const unchanged = 'unchanged' in answer
    if (unchanged && answer.generation !== copy.catalog.generation) throw new SyncError('refused', 'The server’s answer does not fit this device.')
    const wanted = unchanged ? copy.catalog : { ...take(copy, answer), synced: copy.catalog.synced }
    const stored = new Set(await copy.objects())
    const documents = wanted.documents.map((d) => (d.file && !stored.has(d.file.object) ? { ...d, file: undefined } : d))
    const whole = documents.every(current)
    const settled = unchanged && copy.catalog.complete && whole
    if (!settled) {
      await exclude(copy, { ...wanted, documents, complete: false })
      await copy.collect()
      try {
        await download(copy, remote, signal, report, free)
      } catch (e) {
        if (e instanceof SyncError && e.problem === 'changed') continue
        throw e
      }
      // What came in took its time: only the selection as it still is may count as complete.
      signal.throwIfAborted()
      const last = await remote.manifest(copy.catalog.generation)
      if (!('unchanged' in last)) continue
    }
    await copy.commit({ ...copy.catalog, complete: true, synced: now() })
    await copy.collect()
    // The copy is complete whether or not the server hears of it; the next sync says so again.
    await remote.acknowledge(copy.catalog.generation)
    return
  }
  throw new SyncError('changed', 'The vault kept changing during the sync. Try again in a moment.')
}

/** Whether a document's file is here at its version, or the selection holds none. */
const current = (d: Entry) => !d.sha256 || d.file?.sha256 === d.sha256

/** The manifest as a catalog, with the files this device has already. */
function take(copy: OpenCopy, m: Manifest): Omit<Catalog, 'synced'> {
  if (m.vault !== copy.vault) throw new SyncError('unknown', 'This address serves another vault now. Check it before you set this device up again.')
  const ids = new Set(m.documents.map((d) => d.id))
  const sound = m.documents.every(
    (d) =>
      m.scope.areas.includes(d.folder.slice(0, 5)) &&
      m.tiers.some((t) => t.id === d.tier) &&
      Number.isSafeInteger(d.size) &&
      (m.scope.originals ? /^[0-9a-f]{64}$/.test(d.sha256 ?? '') : !d.sha256 && !d.notes),
  )
  if (!m.generation || ids.size !== m.documents.length || !sound) throw new SyncError('refused', 'The server’s answer does not fit this device.')
  const files = new Map(copy.catalog.documents.map((d) => [d.id, d.file]))
  return {
    generation: m.generation,
    version: m.version,
    scope: m.scope,
    tiers: m.tiers,
    unavailable: m.unavailable,
    key: m.key,
    documents: m.documents.map((d) => ({ ...d, file: d.sha256 ? files.get(d.id) : undefined })),
    complete: false,
  }
}

/** Records what the copy may hold before anything is added to it. */
async function exclude(copy: OpenCopy, next: Catalog) {
  try {
    await copy.commit(next)
  } catch (e) {
    if (copy.closed) throw e
    // A full device can refuse even this record. What is excluded goes first and makes the room.
    const kept = new Set(next.documents.map((d) => d.file?.object))
    for (const d of copy.catalog.documents) if (d.file && !kept.has(d.file.object)) await copy.remove(d.file.object)
    await copy.commit(next).catch((again: unknown) => {
      throw storage(again)
    })
  }
}

async function download(
  copy: OpenCopy,
  remote: Remote,
  outer: AbortSignal,
  report?: (progress: Progress) => void,
  free?: () => Promise<number | undefined>,
) {
  const queue = copy.catalog.documents.filter((d) => !current(d))
  if (queue.length === 0) return
  const progress = { files: 0, of: queue.length, bytes: 0, ofBytes: queue.reduce((sum, d) => sum + d.size, 0) }
  report?.({ ...progress })
  const room = await free?.()
  if (room !== undefined && room < progress.ofBytes) throw full()

  const stop = new AbortController()
  const signal = AbortSignal.any([outer, stop.signal])
  const done = new Map<string, StoredFile>()
  let recorded = Date.now()
  let writing = Promise.resolve()
  const record = () => {
    recorded = Date.now()
    writing = writing.then(async () => {
      if (done.size === 0) return
      const batch = new Map(done)
      await copy.commit({ ...copy.catalog, documents: copy.catalog.documents.map((d) => (batch.has(d.id) ? { ...d, file: batch.get(d.id) } : d)) })
      batch.forEach((_, id) => done.delete(id))
    })
    return writing
  }

  async function worker() {
    for (let d = queue.shift(); d; d = queue.shift()) {
      signal.throwIfAborted()
      const { size } = d
      const sha256 = d.sha256!
      const before = progress.bytes
      const content = (await remote.file(d, signal)).pipeThrough(
        checked(size, sha256, (n) => {
          progress.bytes += n
          report?.({ ...progress })
        }),
        { signal },
      )
      let object: string
      try {
        object = await copy.put(content)
      } catch (e) {
        progress.bytes = Math.min(before, progress.bytes)
        throw storage(e)
      }
      done.set(d.id, { object, sha256, size })
      progress.files++
      report?.({ ...progress })
      if (done.size >= BATCH || Date.now() - recorded > BATCH_MS) await record()
    }
  }

  let failure: { reason: unknown } | undefined
  await Promise.all(
    Array.from({ length: Math.min(AT_ONCE, queue.length) }, () =>
      worker().catch((reason: unknown) => {
        // The first failure is the reason; the others only stop because of it.
        failure ??= { reason }
        stop.abort()
      }),
    ),
  )
  // The files that did arrive stay, unless this tab was locked meanwhile.
  try {
    await record()
  } catch (reason) {
    failure ??= { reason: storage(reason) }
  }
  if (outer.aborted) outer.throwIfAborted()
  if (failure) throw failure.reason
}

/** Passes a file on while it counts and hashes it; its end is an error unless it is the version asked for. */
function checked(size: number, sha256: string, passed: (bytes: number) => void) {
  const hash = new Sha256()
  let length = 0
  const wrong = () => new SyncError('changed', 'A document changed while it was fetched.')
  return new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      length += chunk.length
      if (length > size) throw wrong()
      hash.update(chunk)
      passed(chunk.length)
      controller.enqueue(chunk)
    },
    flush() {
      if (length !== size || hash.hex() !== sha256) throw wrong()
    },
  })
}

const full = () => new SyncError('space', 'There is not enough space on this device for the selected files. Free some, or choose fewer areas.')

/** A storage failure in words; anything else as it is. */
function storage(e: unknown): unknown {
  if (e instanceof SyncError || e instanceof LockedError) return e
  return e instanceof DOMException && e.name === 'QuotaExceededError' ? full() : e
}
