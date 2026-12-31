// What this device holds and how current it is, in the same words on Offline access and in the reader.

import { bytes, count, formatDate, relative } from './format.ts'
import { useLoad } from './hooks.ts'
import type { Catalog, Entry } from './offlineStore.ts'
import { removeDevice, type OfflineState } from './offlineSession.ts'
import type { Progress } from './offlineSync.ts'
import { message } from './api.ts'
import { countShared } from './shared.ts'
import { ConfirmButton, Notice } from './ui.tsx'

function summary({ documents, scope, synced }: Catalog) {
  if (scope && !scope.originals) return `Titles and details of ${count(documents.length, 'document')} on this device. The files stay on the server.`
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
          ? <span title={formatDate(catalog.synced)}>Last synced {relative(catalog.synced)}.</span>
          : !syncing && 'Not fully synced yet.'}</span>
      </p>
      {progress && <Download progress={progress} />}
      {catalog.unavailable > 0 && <p className="muted">{count(catalog.unavailable, 'document')} can’t be stored offline, because of quarantine, damage or a missing ID.</p>}
      <SyncProblem problem={problem} />
    </div>
  )
}

function Download({ progress }: { progress: Progress }) {
  return (
    <>
      <progress value={progress.bytes} max={Math.max(1, progress.ofBytes)} aria-label="Download" />
      <p className="muted">{progress.files} of {count(progress.of, 'file')} · {bytes(progress.bytes)} of {bytes(progress.ofBytes)}. Keep chiro open until this finishes.</p>
    </>
  )
}

/** A sync that goes on after the documents locked: how far it is, and nothing about them. */
export function LockedSync({ state: { progress } }: { state: OfflineState }) {
  return (
    <div className="copy-status">
      <p role="status"><strong>{progress ? 'Downloading' : 'Checking for changes…'}</strong>{progress && ' · Documents locked'}</p>
      {progress && <Download progress={progress} />}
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

/** Documents from before chiro asked for it, or a promise the browser took back: the owner should know. */
export function StorageNote({ state }: { state: OfflineState }) {
  const kept = useLoad(async () => (await navigator.storage?.persisted?.()) ?? false, [state.kept])
  if (kept.data !== false) return null
  return (
    <Notice kind="warn">
      <span>
        <strong>The browser may delete these documents when this device runs low on space.</strong>{' '}
        Install chiro as an app, open it from its icon and unlock them again.
      </span>
    </Notice>
  )
}

/** Works without a connection too; the server's list then still names the device. */
export function RemoveDevice({ onRemoved }: { onRemoved: (told: boolean) => void }) {
  const shared = useLoad(() => countShared(), []).data ?? 0
  return (
    <ConfirmButton label="Remove from this device" confirm="Remove" title="Remove offline documents?" className="ghost" danger onConfirm={async () => {
      try {
        onRemoved(await removeDevice())
      } catch (e) {
        return message(e)
      }
    }}>
      <p>This deletes the offline documents and their key from this device. Your vault doesn’t change.</p>
      {shared > 0 && <p>{count(shared, 'shared file that isn’t in the inbox yet is', 'shared files that aren’t in the inbox yet are')} deleted too.</p>}
    </ConfirmButton>
  )
}

/** After a removal: whether anything is left to do. */
export function Removed({ told, onClose }: { told: boolean; onClose: () => void }) {
  return (
    <Notice kind={told ? 'ok' : 'warn'} onClose={onClose}>
      <span>
        The offline documents were removed from this device.
        {!told && <> chiro couldn’t reach the server. When you are online, retire this device under <a href="/mirrors">Mirrors</a>.</>}
      </span>
    </Notice>
  )
}
