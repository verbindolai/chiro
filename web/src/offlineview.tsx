// What this device holds and how current it is, in the same words on Offline access and in the reader.

import { bytes, count, formatDate, relative } from './format.ts'
import { useLoad } from './hooks.ts'
import type { Catalog, Entry } from './offlineStore.ts'
import { removeDevice, type OfflineState } from './offlineSession.ts'
import { message } from './api.ts'
import { ConfirmButton, Notice } from './ui.tsx'

function summary({ documents, scope, synced }: Catalog) {
  if (scope && !scope.originals) return `${count(documents.length, 'catalog entry', 'catalog entries')} on this device. The files stay on the server.`
  const here = documents.filter((d: Entry) => d.file).length
  if (here === documents.length) return synced || here ? `${count(here, 'document')} on this device.` : 'No documents on this device yet.'
  return `${here} of ${count(documents.length, 'document')} on this device.`
}

export function CopyStatus({ state }: { state: OfflineState }) {
  const { catalog, syncing, progress, problem } = state
  if (!catalog) return null
  return (
    <div className="copy-status">
      <p role="status">
        <strong>{catalog.complete ? 'Ready offline' : syncing ? (catalog.synced ? 'Updating' : 'Downloading') : 'Incomplete'}</strong>
        {' · '}{summary(catalog)}{' '}
        <span className="muted">{syncing && !progress ? 'Checking for changes…' : catalog.synced
          ? <span title={formatDate(catalog.synced)}>Last complete sync {relative(catalog.synced)}.</span>
          : !syncing && 'Not completely synced yet.'}</span>
      </p>
      {progress && <>
        <progress value={progress.bytes} max={Math.max(1, progress.ofBytes)} aria-label="Download" />
        <p className="muted">{progress.files} of {count(progress.of, 'file')} · {bytes(progress.bytes)} of {bytes(progress.ofBytes)}. Keep chiro open until this finishes.</p>
      </>}
      {catalog.unavailable > 0 && <p className="muted">Not included: {count(catalog.unavailable, 'document')} in quarantine, damaged or without an ID.</p>}
      <SyncProblem problem={problem} />
    </div>
  )
}

export function SyncProblem({ problem }: { problem: OfflineState['problem'] }) {
  if (!problem || problem.kind === 'busy') return null
  if (problem.kind === 'unreachable') return <p className="muted">{problem.message}</p>
  return (
    <Notice kind={problem.kind === 'signedOut' ? 'info' : 'warn'}>
      <span>
        {problem.message}{' '}
        {problem.kind === 'signedOut' && <a href="/offline-access">Sign in</a>}
        {problem.kind === 'unknown' && <a href="/offline-access">Check this device</a>}
        {problem.kind === 'retired' && 'Its offline documents were removed.'}
      </span>
    </Notice>
  )
}

/** The browser decides whether it may clear what is stored; the owner should know. */
export function StorageNote() {
  const kept = useLoad(async () => (await navigator.storage?.persisted?.()) ?? false, [])
  if (kept.data !== false) return null
  return <p className="setting-help">This browser may clear offline documents when space runs low. Your archive on the server stays complete.</p>
}

/** Works without a connection too; the server's list then still names the device. */
export function RemoveDevice({ onRemoved }: { onRemoved: (told: boolean) => void }) {
  return (
    <ConfirmButton label="Remove from this device" confirm="Remove" title="Remove offline documents?" className="ghost" danger onConfirm={async () => {
      try {
        onRemoved(await removeDevice())
      } catch (e) {
        return message(e)
      }
    }}>
      <p>This deletes the offline documents and their key from this device. Your archive on the server stays unchanged.</p>
    </ConfirmButton>
  )
}

/** After a removal: whether anything is left to do. */
export function Removed({ told }: { told: boolean }) {
  return (
    <Notice kind={told ? 'ok' : 'warn'}>
      <span>
        The offline documents are removed from this device.
        {!told && <> The server could not be told. When you are online, retire this device on <a href="/mirrors">Mirrors</a>.</>}
      </span>
    </Notice>
  )
}
