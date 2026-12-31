import { useDeferredValue, useEffect, useMemo, useState } from 'react'
import { currentInstallation } from '../deviceMirrors.ts'
import { bytes, count, formatDate, typeName } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon, Wordmark } from '../icons.tsx'
import { Markdown } from '../markdown.tsx'
import { browserDisk } from '../offlineDisk.ts'
import { lostCopy } from '../offlineKept.ts'
import { SampleTicket } from '../offlinesample.tsx'
import { AVAILABILITY, foldersOf, searchDocuments } from '../offlineSearch.ts'
import { lockCopy, readFile, sync, unlockCopy, useOffline, type OfflineState } from '../offlineSession.ts'
import { availability, type Catalog, type Entry } from '../offlineStore.ts'
import type { Sample } from '../offlineTest.ts'
import { CopyStatus, LockedSync, Removed, RemoveDevice, StorageNote, SyncProblem } from '../offlineview.tsx'
import { Plain } from '../plain.tsx'
import { SHARE_PATH, countShared, testRecord } from '../shared.ts'
import { StartPage, Waiting } from '../startpage.tsx'
import { AreaTab, Empty, ErrorBox, Loading, Notice, TierBadge } from '../ui.tsx'
import { passkeyError } from '../webauthn.ts'

/** A local entry point: it starts without asking the server anything. */
export default function Offline() {
  const state = useOffline()
  if (state.catalog) return <Library state={state} catalog={state.catalog} />
  return <Locked state={state} />
}

/** Shared files need the server to reach the inbox; without one, this says that they are here. */
function SharedWaiting() {
  const shared = useLoad(() => countShared(), []).data ?? 0
  if (!shared) return null
  return <Notice><span>{count(shared, 'shared file waits', 'shared files wait')} in this browser. <a href={SHARE_PATH}>Add {shared === 1 ? 'it' : 'them'} to the inbox</a> when you have a connection.</span></Notice>
}

function Locked({ state }: { state: OfflineState }) {
  const [removed, setRemoved] = useState<boolean>()
  const local = useLoad(async () => ({
    head: !!(await browserDisk.head()), device: !!(await currentInstallation()), sample: await testRecord<Sample>(), lost: !!(await lostCopy()),
  }), [removed, state.problem?.kind])
  const [error, setError] = useState('')
  const [busy, run] = useFlight()
  const data = local.data

  function unlock() {
    setError('')
    void run(() => unlockCopy().catch((e: unknown) => setError(passkeyError(e))))
  }

  return (
    <StartPage foot={<>
      <span><a href="/vault">All documents</a>&nbsp;<span className="muted">(needs a connection)</span></span>
      {(data?.head || data?.device) && <RemoveDevice onRemoved={setRemoved} />}
    </>}>
      {(data || local.error) && <h2>Offline documents</h2>}
      {data?.head && <p className="muted">Locked. Your passkey opens them, even without a connection.</p>}
      {removed !== undefined && <Removed told={removed} onClose={() => setRemoved(undefined)} />}
      {error && <ErrorBox error={error} onClose={() => setError('')} />}
      <SyncProblem problem={state.problem} />
      <SharedWaiting />
      {local.error ? <ErrorBox error={local.error} onRetry={local.reload} /> : !data ? <Waiting what="Checking this device" /> : <>
        {data.head ? <>
          <button type="button" className="primary start-go" disabled={busy} onClick={unlock}>
            <Icon name="passkeys" size={18} /> {busy ? 'Unlocking…' : 'Unlock'}
          </button>
          <StorageNote state={state} />
          {state.syncing && <LockedSync state={state} />}
        </> : data.lost ? <Notice kind="warn">
          <span><strong>The browser deleted the offline documents on this device.</strong> Your vault didn’t change. When you are online, download them again under <a href="/offline-access">Offline access</a>.</span>
        </Notice> : data.device ? <p>No documents are stored on this device yet. When you are online, download them under <a href="/offline-access">Offline access</a>.</p>
          : !data.sample && removed === undefined && <p>Nothing is stored on this device. When you are online, you can set up <a href="/offline-access">Offline access</a>.</p>}
        {data.sample && <details open={!data.head}>
          <summary>Sample ticket</summary>
          <SampleTicket record={data.sample} />
        </details>}
      </>}
    </StartPage>
  )
}

/** The most rows shown at once: a search finds the others. */
const ROWS = 200

function Library({ state, catalog }: { state: OfflineState; catalog: Catalog }) {
  const [text, setText] = useState('')
  const [folder, setFolder] = useState('')
  const [type, setType] = useState('')
  const [here, setHere] = useState(false)
  const [rows, setRows] = useState(ROWS)
  const [open, setOpen] = useState<string | null>(null)
  const words = useDeferredValue(text)
  const { documents } = catalog
  const found = useMemo(() => searchDocuments(documents, { text: words, folder, type, here }), [documents, words, folder, type, here])
  const folders = useMemo(() => foldersOf(documents), [documents])
  const types = useMemo(() => [...new Set(documents.flatMap((d) => d.type ?? []))].sort(), [documents])
  const shown = open === null ? undefined : documents.find((d) => d.id === open)

  // The way back closes the document. The history learns that one was open, not which.
  useEffect(() => {
    const back = () => {
      setOpen(null)
    }
    window.addEventListener('popstate', back)
    return () => window.removeEventListener('popstate', back)
  }, [])

  function show(d: Entry) {
    window.history.pushState({ document: true }, '')
    setOpen(d.id)
    window.scrollTo(0, 0)
  }

  return (
    <main className="offline">
      <header className="offline-bar">
        <Wordmark />
        <span className="offline-actions">
          <button type="button" disabled={state.syncing} onClick={() => void sync()}>{state.syncing ? 'Syncing…' : 'Sync now'}</button>
          <button type="button" onClick={() => lockCopy()}><Icon name="lock" size={16} /> Lock</button>
        </span>
      </header>
      {open !== null && (shown ? <Reader key={shown.id} entry={shown} tiers={catalog.tiers} /> : <>
        <Back />
        <Notice>This document is no longer selected for this device.</Notice>
      </>)}
      {/* Kept while a document is open, so the list stands as it was on the way back. */}
      <div hidden={open !== null}>
        <h1>Offline documents</h1>
        <CopyStatus state={state} />
        <StorageNote state={state} />
        <SharedWaiting />
        <div className="vault-search" role="search">
          <Icon name="search" />
          <input type="search" autoComplete="off" placeholder="Search titles, senders, folders, tags and notes" aria-label="Search offline documents"
            value={text} onChange={(e) => { setText(e.target.value); setRows(ROWS) }} />
        </div>
        <div className="filters">
          <label>Folder
            <select value={folder} onChange={(e) => setFolder(e.target.value)}>
              <option value="">all</option>
              {folders.map((f) => <option key={f} value={f}>{'\u00a0'.repeat(3 * (f.split('/').length - 1)) + f.split('/').pop()}</option>)}
            </select>
          </label>
          {types.length > 0 && <label>Type
            <select value={type} onChange={(e) => setType(e.target.value)}>
              <option value="">all</option>
              {types.map((t) => <option key={t} value={t}>{typeName(t)}</option>)}
            </select>
          </label>}
          <label className="check">
            <input type="checkbox" checked={here} onChange={(e) => setHere(e.target.checked)} />
            Only documents that open offline
          </label>
        </div>
        {found.length === 0 ? <Empty icon="search">{documents.length ? 'No document matches.' : state.syncing ? 'The first documents are being downloaded.' : 'No documents yet.'}</Empty> : <>
          <p className="muted" role="status">{count(found.length, 'document')}</p>
          <div className="doc-list">{found.slice(0, rows).map((d) => <Row key={d.id} entry={d} onOpen={show} />)}</div>
          {found.length > rows && <button type="button" onClick={() => setRows(rows + ROWS)}>Show more</button>}
        </>}
        <p className="offline-foot"><a href="/offline-access">Offline access settings</a> · <a href="/vault">All documents</a> <span className="muted">(both need a connection)</span></p>
      </div>
    </main>
  )
}

function Row({ entry, onOpen }: { entry: Entry; onOpen: (d: Entry) => void }) {
  const is = availability(entry)
  const { label, help } = AVAILABILITY[is]
  const number = /^[\d.]+/.exec(entry.folder.split('/').pop() ?? '')?.[0]
  return (
    <button type="button" className="doc-row" onClick={() => onOpen(entry)}>
      <span className="doc-tier"><TierBadge tier={entry.tier} compact /></span>
      <span className="doc-main">
        <span className="doc-title">{entry.title}</span>
        {entry.encrypted && <span className="muted" title="Encrypted: opens with your passkey."><Icon name="lock" size={14} label="Encrypted" /></span>}
        {is === 'ready' ? !entry.encrypted && <span className="offline-ready" title={help}><Icon name="check" size={14} label={label} /></span> : <span className="flag" title={help}>{label}</span>}
      </span>
      <span className="doc-from">{entry.correspondent}</span>
      <span className="doc-where" title={entry.folder}><AreaTab path={entry.folder} />{number && <span className="jd">{number}</span>}</span>
      <span className="doc-date">{entry.date ? formatDate(entry.date) : ''}</span>
    </button>
  )
}

const Back = () => <p><button type="button" className="ghost" onClick={() => window.history.back()}><Icon name="chevronLeft" size={16} /> All documents</button></p>

function Reader({ entry, tiers }: { entry: Entry; tiers: Catalog['tiers'] }) {
  const [plain, setPlain] = useState<Uint8Array>()
  const [error, setError] = useState('')
  const [tries, setTries] = useState(0)
  const object = entry.file?.object
  const is = availability(entry)
  const opens = is === 'ready' || is === 'stale'
  const locked = !!entry.encrypted
  // The tap that opened this page asks for the passkey; a later version does not ask by itself.
  const [asked, setAsked] = useState(object)

  // A new version replaces the shown one; what was decrypted is wiped when it leaves the screen.
  useEffect(() => {
    if (!object || !opens || (locked && asked !== object)) return
    let live = true
    let held: Uint8Array | undefined
    // A moment later, so that an effect undone at once asks for no passkey.
    Promise.resolve().then(() => (live ? readFile(entry) : new Uint8Array())).then((data) => {
      if (!live) return void data.fill(0)
      held = data
      setError('')
      setPlain(data)
    }, (e: unknown) => {
      if (live) setError(passkeyError(e))
    })
    return () => {
      live = false
      held?.fill(0)
      setPlain(undefined)
    }
    // The object names the content; the entry around it changes with every sync.
  }, [object, opens, tries, asked]) // oxlint-disable-line react-hooks/exhaustive-deps

  return (
    <article>
      <Back />
      <h1>{entry.title}</h1>
      <p className="muted">{[entry.correspondent, entry.date && formatDate(entry.date)].filter(Boolean).join(' · ')}</p>
      {is === 'stale' && <Notice kind="warn">This is an older version. You get the current one with the next sync.</Notice>}
      {is === 'missing' && <Notice>{entry.sha256 ? 'This file is not on this device yet. You get it with the next sync.' : 'Only titles and details are stored on this device.'} <a href={`/documents/${encodeURIComponent(entry.id)}`}>Open it on the server</a> when you have a connection.</Notice>}
      {is === 'unsupported' && <Notice>chiro can’t show this type of file offline. <a href={`/documents/${encodeURIComponent(entry.id)}`}>Open it on the server</a> when you have a connection.</Notice>}
      {error ? <ErrorBox error={error} onRetry={() => { setError(''); setTries(tries + 1) }} /> : opens && (plain
        ? <Plain media={entry.media} name={entry.fileName} title={entry.title} bytes={plain} instead="Open it on the server when you have a connection." />
        : locked && asked !== object ? <p><button type="button" className="primary" onClick={() => setAsked(object)}><Icon name="lock" size={16} /> Unlock</button></p>
        : <Loading what={locked ? 'Waiting for your passkey' : 'Decrypting'} />)}
      {entry.notes && (!locked || plain) && <section className="panel"><h2>Notes</h2><Markdown source={entry.notes} /></section>}
      <h2>Details</h2>
      <dl className="facts">
        {entry.type && <><dt>Type</dt><dd>{typeName(entry.type)}</dd></>}
        <dt>Folder</dt><dd>{entry.folder.split('/').join(' › ')}</dd>
        <dt>Tier</dt><dd>{tiers.find((t) => t.id === entry.tier)?.name ?? entry.tier}</dd>
        {!!entry.tags?.length && <><dt>Tags</dt><dd>{entry.tags.join(', ')}</dd></>}
        <dt>File</dt><dd className="break">{entry.fileName} <span className="muted">({bytes(entry.file?.size ?? entry.size)})</span></dd>
      </dl>
    </article>
  )
}
