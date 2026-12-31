import { useRef, useState } from 'react'
import { api, message } from '../api.ts'
import { GUIDE } from '../docs.ts'
import { canonicalName } from '../fileName.ts'
import { FLAG_NAMES, bytes, clearable, count, fileKind, folderName, isQuarantined, tierName } from '../format.ts'
import { useLoad, useMedia, useRefresh } from '../hooks.ts'
import { NotAnAttackChecklist, NotAnAttackPanel, PlanCard } from '../planview.tsx'
import { SuggestInput, TagInput } from '../combobox.tsx'
import { FolderPicker, type FolderHint } from '../folderpicker.tsx'
import { QuarantineBanner } from '../quarantine.tsx'
import { navigate, useLocation } from '../router.ts'
import type { DocDetail, Done, FileAnswer, FolderNode, InboxAnswer, InboxDoc, PlanView, Suggestion, Vocabulary } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FolderName, Link, Loading, Menu, Notice, PageHeader } from '../ui.tsx'
import { Icon } from '../icons.tsx'
import { PdfView } from '../pdfview.tsx'
import { findNode } from '../vault.ts'
import { keepPages, keptPages, scanFile, type ScanPage } from '../scan.ts'
import { ScanDialog } from '../scanview.tsx'
import { FILING, ruleFrom } from '../filing.ts'
import { RuleDialog } from '../ruleform.tsx'
import { SHARE_PATH, countShared } from '../shared.ts'
import {
  changeDraft,
  draftValues,
  fileRequest,
  keepDrafts,
  keptDrafts,
  suggestedValues,
  type Draft,
  type FormValues,
} from '../suggested.ts'

/** What a document waits for, while OCR or the classifier works on it. */
const WAITING = { text: 'reading its text…', suggestion: 'looking for its folder…' }

/** The inbox: chiro's suggestion for each new document; file one, or accept them all. */
export default function Inbox() {
  const inbox = useLoad(() => api.get<InboxAnswer>('/api/inbox'), [])
  // The forms' suggestions: the folders and what filed documents say.
  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const vocabulary = useLoad(() => api.get<Vocabulary>('/api/vocabulary'), [])
  // The document a link opened (`?item=`, from the page of shared files too), until another is picked.
  const [selected, setSelected] = useState<string | null>(() => new URLSearchParams(window.location.search).get('item'))
  // Files shared from another app that still wait in this browser for the owner to add them.
  const shared = useLoad(() => countShared(), [])
  const [review, setReview] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  /** The document just moved to the trash from here, for its undo. */
  const [trashed, setTrashed] = useState<{ id: string; name: string } | null>(null)

  // What the owner changed and has not filed: kept while they look at other documents, for the list too.
  const [drafts, setDrafts] = useState(keptDrafts)
  const [today] = useState(() => new Date().toISOString().slice(0, 10))
  const valuesOf = (d: InboxDoc) => draftValues(d.doc.id ? drafts[d.doc.id] : undefined, suggestedValues(d, today))

  function setDraft(id: string, change: (draft: Draft | undefined) => Draft | undefined) {
    // From the kept ones, not this render's: two changes may come in one event.
    const { [id]: before, ...others } = keptDrafts()
    const draft = change(before)
    keepDrafts(draft ? { ...others, [id]: draft } : others)
    setDrafts(keptDrafts())
  }

  // Quarantine first among what to look at: `?show=quarantine` lists only those.
  const { query: params } = useLocation()
  const onlyQuarantine = params.get('show') === 'quarantine'
  // Who brought them: `?from=client:<id>`, `mirror:<name>`, or `you` for the owner's own.
  const from = params.get('from')
  const all = inbox.data?.documents ?? []
  const quarantined = all.filter((d) => isQuarantined(d.doc)).length
  const origins = originsOf(all)
  const origin = origins.find((o) => o.key === from)
  const docs = all.filter(
    (d) => (!onlyQuarantine || quarantined === 0 || isQuarantined(d.doc)) && (!from || origins.length === 0 || originOf(d) === from),
  )
  const current = docs.find((d) => d.doc.id === selected) ?? docs.find((d) => d.adopted) ?? null
  // On a phone the list and the open document take turns. The address names the open one, so
  // Back (the gesture too) returns to the list; on a wide screen they stand side by side.
  const narrow = useMedia('(max-width: 900px)')
  // On a phone the header keeps two buttons beside the title; the rest go into More.
  const phone = useMedia('(max-width: 640px)')
  const listUrl = inboxUrl(onlyQuarantine, from)
  const itemUrl = (id: string) => inboxUrl(onlyQuarantine, from, id)
  const opened = params.get('item')
  const shown = narrow ? (opened ? (docs.find((d) => d.doc.id === opened) ?? null) : null) : current
  const single = narrow && shown !== null

  // Files and better suggestions come in while the page is open, soon while chiro works on them. The document
  // in the form stays the one in it, wherever a new file goes in the list.
  useRefresh(
    () => {
      const open = current?.doc.id
      if (open) setSelected((id) => id ?? open)
      inbox.reload()
    },
    inbox.data?.working ? 3_000 : 15_000,
  )

  /** Opens [id], or the list for null; on a phone it is a step Back undoes. */
  function pick(id: string | null, replace = false) {
    if (!narrow) setSelected(id)
    else navigate(id ? itemUrl(id) : listUrl, { replace: replace || !id })
  }

  /** After filing or trashing on a phone: the next document waiting, else the list. */
  function next(done: InboxDoc) {
    if (!narrow) return setSelected(null)
    const i = docs.indexOf(done)
    const after = [...docs.slice(i + 1), ...docs.slice(0, Math.max(i, 0))].find((d) => d.adopted && d.doc.id)
    pick(after?.doc.id ?? null, true)
  }
  const withFolder = all.filter(
    (d) => d.adopted && valuesOf(d).folder.trim() && !d.waiting && (!d.opaque || (d.doc.id && drafts[d.doc.id])),
  ).length
  // Flagged so that "Not an attack" clears it, to answer for several at once.
  const suspects = all.filter((d) => d.doc.id && clearable(d.doc.flags).length > 0)
  const [clearing, setClearing] = useState(false)

  async function notAnAttackAll(ids: string[]) {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<Done>('/api/not-an-attack', { docs: ids })
      setNotice(done.message ?? 'Cleared.')
      setClearing(false)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
      inbox.reload()
    }
  }

  /**
   * A scan nobody wants: to the trash, as the document page does it (a plan by `user`), applied at
   * once when chiro sees no risk in it; a held document's plan is shown first. The trash keeps it
   * until its retention ends, and Undo here brings it back.
   */
  async function trash(item: InboxDoc) {
    const id = item.doc.id
    if (!id) return
    setBusy(true)
    setError(null)
    setNotice(null)
    try {
      const plan = await api.post<PlanView>(`/api/documents/${id}/trash`)
      if (plan.risks.length > 0) {
        setReview(plan)
        return
      }
      await api.post(`/api/plans/${plan.id}/apply`)
      setTrashed({ id, name: item.doc.fileName })
      next(item)
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function undoTrash() {
    if (!trashed) return
    setBusy(true)
    setError(null)
    try {
      const plan = await api.post<PlanView>(`/api/documents/${trashed.id}/restore`)
      await api.post(`/api/plans/${plan.id}/apply`)
      setNotice(`${trashed.name} is back in the inbox.`)
      pick(trashed.id, true)
      setTrashed(null)
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  // Your decision that it is no attack; the flags it can clear come out and stay out.
  async function notAnAttack(item: InboxDoc) {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<Done>(`/api/documents/${item.doc.id}/not-an-attack`, {})
      setNotice(done.message ?? 'Cleared.')
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function acceptAll() {
    const known = inbox.data?.folders ?? []
    // As the list shows them: with what the owner changed.
    const edited = Object.fromEntries(
      all.flatMap((d) => {
        const draft = d.doc.id ? drafts[d.doc.id] : undefined
        if (!draft || d.waiting) return []
        const values = valuesOf(d)
        return [[d.doc.id, fileRequest(values, isNewFolder(values.folder, known) && draft.tier ? draft.tier : null)]]
      }),
    )
    setBusy(true)
    setError(null)
    try {
      const { plan } = await api.post<{ plan?: PlanView | null }>('/api/inbox/accept-all', { edited })
      if (plan) setReview(plan)
      else setNotice('No document has a folder yet. File them one by one.')
    } catch (e) {
      // The server names each document whose filing it refused.
      setError(`Nothing was filed. ${message(e)}`)
    } finally {
      setBusy(false)
    }
  }

  async function intake() {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<{ message?: string }>('/api/inbox/intake')
      setNotice(done.message ?? 'Done.')
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      {single && (
        <nav className="inbox-back" aria-label="Inbox">
          <button type="button" className="link" onClick={() => (window.history.length > 1 ? window.history.back() : pick(null))}>
            <Icon name="chevronLeft" size={18} />
            Inbox ({docs.length})
          </button>
          <span className="muted">
            {docs.indexOf(shown) + 1} of {docs.length}
          </span>
        </nav>
      )}
      <PageHeader
        title="Inbox"
        docs={GUIDE.documentsAdd}
        hidden={single}
      >
        {!phone && (
          <Link className="button" to={FILING}>
            Filing rules
          </Link>
        )}
        <Capture
          onDone={(msg, id) => {
            setNotice(msg)
            if (id) pick(id)
            inbox.reload()
          }}
          onError={setError}
        />
        {phone ? (
          <Menu title="More for the inbox" className="ghost icon-only" label={<Icon name="more" size={20} />}>
            {docs.some((d) => !d.adopted) && (
              <button type="button" className="menu-item" disabled={busy} onClick={() => void intake()}>
                Read new files now
              </button>
            )}
            <button type="button" className="menu-item" disabled={busy || withFolder === 0} onClick={() => void acceptAll()}>
              Accept all{withFolder ? ` (${withFolder})` : ''}…
            </button>
            <Link className="menu-item" to={FILING}>
              Filing rules
            </Link>
          </Menu>
        ) : (
          <>
            {docs.some((d) => !d.adopted) && (
              <button type="button" disabled={busy} onClick={() => void intake()}>
                <Icon name="history" size={16} />
                Read new files now
              </button>
            )}
            <button type="button" disabled={busy || withFolder === 0} onClick={() => void acceptAll()}>
              <Icon name="check" size={16} />
              Accept all{withFolder ? ` (${withFolder})` : ''}…
            </button>
          </>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {!single && (shared.data ?? 0) > 0 && (
        <Notice>
          <span>
            {count(shared.data!, 'shared file waits', 'shared files wait')} in this browser.{' '}
            <Link to={SHARE_PATH}>{shared.data === 1 ? 'Add it to the inbox' : 'Add them to the inbox'}</Link>
          </span>
        </Notice>
      )}
      {trashed && (
        <Notice kind="ok" onClose={() => setTrashed(null)}>
          <span className="undo-line">
            <Icon name="trash" size={16} />
            Moved {trashed.name} to the trash.
            <button type="button" className="small" disabled={busy} onClick={() => void undoTrash()}>
              Undo
            </button>
          </span>
        </Notice>
      )}
      {review && (
        <PlanCard
          plan={review}
          compact
          onDone={(outcome, msg) => {
            setReview(null)
            setNotice(outcome === 'applied' ? (msg ?? 'Applied.') : 'Plan rejected; nothing changed.')
            inbox.reload()
          }}
        />
      )}
      {clearing && suspects.length > 0 && (
        <NotAnAttackChecklist
          files={suspects.map((d) => ({
            key: d.doc.id!,
            title: valuesOf(d).title || d.doc.title,
            detail: d.doc.fileName,
            others: d.doc.flags,
          }))}
          busy={busy}
          onConfirm={(ids) => void notAnAttackAll(ids)}
          onCancel={() => setClearing(false)}
        />
      )}
      {inbox.error && <ErrorBox error={inbox.error} onRetry={inbox.reload} />}
      {!inbox.data && !inbox.error && <Loading />}
      {inbox.data && all.length === 0 && (
        <Empty icon="inbox">The inbox is empty.</Empty>
      )}
      {all.length > 0 && (
        <div className="inbox">
          <div className="inbox-side" hidden={single}>
            <div className="inbox-bar">
              <div className="tabs" role="group" aria-label="Show">
                <button
                  type="button"
                  className={`tab${onlyQuarantine && quarantined > 0 ? '' : ' active'}`}
                  aria-pressed={!onlyQuarantine || quarantined === 0}
                  onClick={() => navigate(inboxUrl(false, from), { replace: true })}
                >
                  All <span className="tab-count">{all.length}</span>
                </button>
                {quarantined > 0 && (
                  <button
                    type="button"
                    className={`tab${onlyQuarantine ? ' active' : ''}`}
                    aria-pressed={onlyQuarantine}
                    onClick={() => navigate(inboxUrl(true, from), { replace: true })}
                  >
                    Quarantine <span className="tab-count">{quarantined}</span>
                  </button>
                )}
              </div>
              {origins.length > 0 && (
                <Menu
                  title={origin ? `From ${origin.key === 'you' ? 'you' : origin.name}` : 'Filter by who added it'}
                  className={`ghost icon-only${origin ? ' on' : ''}`}
                  label={<Icon name="filter" size={18} />}
                >
                  <button type="button" className="menu-item" aria-pressed={!origin} onClick={() => navigate(inboxUrl(onlyQuarantine, null), { replace: true })}>
                    From everyone <span className="tab-count">{all.length}</span>
                  </button>
                  {origins.map((o) => (
                    <button
                      key={o.key}
                      type="button"
                      className="menu-item"
                      aria-pressed={origin?.key === o.key}
                      onClick={() => navigate(inboxUrl(onlyQuarantine, o.key), { replace: true })}
                    >
                      From {o.key === 'you' ? 'you' : o.name} <span className="tab-count">{o.count}</span>
                    </button>
                  ))}
                </Menu>
              )}
            </div>
            {origin && (
              <p className="inbox-line muted">
                <span>From {origin.key === 'you' ? 'you' : origin.name}</span>
                <button type="button" className="ghost" onClick={() => navigate(inboxUrl(onlyQuarantine, null), { replace: true })}>
                  Show all
                </button>
              </p>
            )}
            {onlyQuarantine && suspects.length > 1 && (
              <p className="inbox-line muted">
                <span>{suspects.length} can be cleared</span>
                <button type="button" className="ghost" aria-expanded={clearing} disabled={busy} onClick={() => setClearing(!clearing)}>
                  Not an attack…
                </button>
              </p>
            )}
            {docs.length === 0 && <p className="muted">Nothing here.</p>}
            <ul className="inbox-list" aria-label="Documents in the inbox">
              {docs.map((d) => (
                <li key={d.doc.id ?? d.doc.path}>
                  <button
                    className={`inbox-item ${shown?.doc.id === d.doc.id && d.doc.id ? 'selected' : ''}${isQuarantined(d.doc) ? ' quarantined' : ''}`}
                    disabled={!d.adopted}
                    onClick={() => pick(d.doc.id)}
                  >
                    <Icon name={fileKind(d.doc).icon} className="inbox-kind" />
                    <span className="inbox-text">
                      <span className="doc-title">{valuesOf(d).title || d.doc.title}</span>
                      {isQuarantined(d.doc) ? (
                        <span className="doc-meta inbox-flags">{d.doc.flags.map((f) => FLAG_NAMES[f] ?? f.replace(/_/g, ' ')).join(', ')}</span>
                      ) : (
                        <span className="doc-meta inbox-folder">
                          {!d.adopted ? (
                            'new, will be read in a moment'
                          ) : d.waiting && valuesOf(d).folder === (d.suggestion?.folder ?? '') ? (
                            WAITING[d.waiting]
                          ) : valuesOf(d).folder ? (
                            <FolderName path={valuesOf(d).folder} tab />
                          ) : (
                            'no folder yet'
                          )}
                        </span>
                      )}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          </div>
          {shown && (
            <FileForm
              key={shown.doc.id}
              item={shown}
              values={valuesOf(shown)}
              tier={(shown.doc.id && drafts[shown.doc.id]?.tier) || ''}
              onChange={(change) => setDraft(shown.doc.id!, (draft) => changeDraft(draft, suggestedValues(shown, today), change))}
              folders={inbox.data?.folders ?? []}
              categories={inbox.data?.categories ?? []}
              tiers={inbox.data?.tiers ?? []}
              tree={tree.data ?? null}
              vocabulary={vocabulary.data ?? null}
              busy={busy}
              onTrash={() => void trash(shown)}
              onNotAnAttack={() => void notAnAttack(shown)}
              onFiled={(msg) => {
                setDraft(shown.doc.id!, () => undefined)
                setTrashed(null)
                setNotice(msg)
                next(shown)
                inbox.reload()
                tree.reload()
                vocabulary.reload()
              }}
              onReview={setReview}
            />
          )}
        </div>
      )}
    </>
  )
}

/** The inbox's address with its filters and the open document. */
function inboxUrl(quarantine: boolean, from: string | null, item?: string): string {
  const q = new URLSearchParams()
  if (quarantine) q.set('show', 'quarantine')
  if (from) q.set('from', from)
  if (item) q.set('item', item)
  const query = q.toString()
  return query ? `/inbox?${query}` : '/inbox'
}

/** Who brought a document in, as the filter names it: its client's or mirror's source, or `you`. */
function originOf(d: InboxDoc): string {
  return d.addedBy && d.source ? d.source : 'you'
}

/** The filter's choices: each client and mirror with documents waiting, then yours; none when all are yours. */
function originsOf(docs: InboxDoc[]): { key: string; name: string; count: number }[] {
  const byKey = new Map<string, { key: string; name: string; count: number }>()
  for (const d of docs) {
    const key = originOf(d)
    const entry = byKey.get(key) ?? { key, name: key === 'you' ? 'You' : (d.addedBy ?? key), count: 0 }
    entry.count++
    byKey.set(key, entry)
  }
  const others = [...byKey.values()].filter((o) => o.key !== 'you').sort((a, b) => a.name.localeCompare(b.name))
  if (others.length === 0) return []
  const yours = byKey.get('you')
  return yours ? [...others, yours] : others
}

/** Whether [folder] is an ID folder chiro does not have yet, by the [known] ones. */
function isNewFolder(folder: string, known: string[]): boolean {
  return folder.trim() !== '' && !known.includes(folder.trim().replace(/\/+$/, ''))
}

function FileForm({
  item,
  values,
  tier,
  onChange,
  folders,
  categories,
  tiers,
  tree,
  vocabulary,
  busy: pageBusy,
  onTrash,
  onNotAnAttack,
  onFiled,
  onReview,
}: {
  item: InboxDoc
  /** What the fields hold: chiro's suggestion, with the owner's changes, which the page keeps. */
  values: FormValues
  tier: string
  onChange: (change: Partial<FormValues> & { tier?: string }) => void
  folders: string[]
  categories: string[]
  tiers: string[]
  tree: FolderNode | null
  vocabulary: Vocabulary | null
  busy: boolean
  onTrash: () => void
  onNotAnAttack: () => void
  onFiled: (message: string) => void
  onReview: (plan: PlanView) => void
}) {
  const s = item.suggestion
  const { folder, title, date, correspondent, type, tags } = values
  const setFolder = (folder: string) => onChange({ folder })
  const setTitle = (title: string) => onChange({ title })
  const setDate = (date: string) => onChange({ date })
  const setCorrespondent = (correspondent: string) => onChange({ correspondent })
  const setType = (type: string) => onChange({ type })
  const setTags = (tags: string[]) => onChange({ tags })
  const setTier = (tier: string) => onChange({ tier })
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  /** "Not an attack" asked, and waiting for your answer. */
  const [clearing, setClearing] = useState(false)
  const id = item.doc.id!
  // What the checks found, for the quarantine banner: only a flagged document asks.
  const flagged = isQuarantined(item.doc)
  // Loaded again when its flags change: after "Not an attack" a file with JavaScript stays in quarantine, without the why.
  const detail = useLoad(
    () => (flagged ? api.get<DocDetail>(`/api/documents/${id}`) : Promise.resolve(null)),
    [id, flagged, item.doc.flags.join(' ')],
  )
  const isNew = isNewFolder(folder, folders)
  // The owner chose another folder there is: the moment to make a rule of it.
  const moved = folder !== '' && !isNew && folder !== (s?.folder ?? '')
  const waitingFolder = Boolean(item.waiting) && !s?.folder
  const [making, setMaking] = useState(false)
  const [ruleSaved, setRuleSaved] = useState<string | null>(null)
  // Folders to offer before anything is typed: chiro's suggestion, the correspondent's usual one.
  const usual = vocabulary?.correspondents.find((t) => t.value === correspondent.trim())?.folder
  const hints: FolderHint[] = [
    ...(s?.folder ? [{ path: s.folder, why: s.byRule?.folder ? `your rule ${s.byRule.folder}` : s.by ? `suggested by ${s.by}` : 'suggested' }] : []),
    ...(s?.rules?.folder ? [{ path: s.rules.folder, why: 'chiro’s own guess' }] : []),
    ...(usual ? [{ path: usual, why: `usual for ${correspondent.trim()}` }] : []),
  ]
  const category = folder.split('/').slice(0, 2).join('/')
  const area = folder.split('/')[0]
  // A new category comes with a new ID in an area there is; the server checks the numbers.
  const newCategory = isNew && !categories.includes(category)
  const badCategory = newCategory && (!tree?.children.some((a) => a.path === area) || folder.split('/').length !== 3)
  // What the new folder gets without a tier of its own, and whether a folder above sets it: then a
  // tier here can only be stricter, as in the folder settings.
  const above = tree ? [findNode(tree, area), findNode(tree, category)] : []
  const inherited = above[1]?.tier ?? above[0]?.tier ?? null
  const setAbove = above.some((n) => n?.ownTier)
  const noEffect = (t: string) => setAbove && inherited !== null && tiers.indexOf(t) < tiers.indexOf(inherited)

  async function file() {
    setBusy(true)
    setError(null)
    try {
      const answer = await api.post<FileAnswer>(`/api/inbox/${id}/file`, fileRequest(values, isNew && tier ? tier : null))
      if (answer.applied) onFiled(answer.message ?? `Filed ${title}.`)
      else onReview(answer.plan)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="file-form">
      <QuarantineBanner
        flags={item.doc.flags}
        zone="inbox"
        pdf={detail.data?.pdf}
        injection={detail.data?.injection}
        actions={
          <>
            {clearable(item.doc.flags).length > 0 && (
              <button type="button" disabled={busy || pageBusy} aria-expanded={clearing} onClick={() => setClearing(!clearing)}>
                Not an attack…
              </button>
            )}
            <ConfirmButton label="Move to trash" title="Move it to the trash?" confirm="Move to trash" danger={false} disabled={busy || pageBusy} onConfirm={onTrash}>
            </ConfirmButton>
            {clearing && clearable(item.doc.flags).length > 0 && (
              <NotAnAttackPanel
                files={1}
                others={item.doc.flags}
                busy={busy || pageBusy}
                onConfirm={onNotAnAttack}
                onCancel={() => setClearing(false)}
              />
            )}
          </>
        }
      />
      <div className="file-preview">
        {item.doc.fileName.toLowerCase().endsWith('.pdf') ? (
          <PdfView id={id} title={item.doc.fileName} small />
        ) : /\.(png|jpe?g|gif|webp)$/i.test(item.doc.fileName) ? (
          <div className="image-frame">
            <img src={`/api/documents/${id}/file`} alt={item.doc.fileName} />
          </div>
        ) : (
          <Notice>
            <Link to={`/documents/${id}`}>Open {item.doc.fileName}</Link>
          </Notice>
        )}
        <p className="muted">
          {item.doc.fileName} {item.size ? `· ${bytes(item.size)}` : ''} {item.pages ? `· ${item.pages} page${item.pages === 1 ? '' : 's'}` : ''}
          {item.addedBy && ` · added by ${item.addedBy}`}
          {item.ocr === true && ' · OCR text added'}
          {!item.waiting && s?.by && ` · suggested by ${s.by}`} · <Link to={`/documents/${id}`}>details</Link>
        </p>
      </div>
      <form
        className="file-form-body"
        onSubmit={(e) => {
          e.preventDefault()
          void file()
        }}
      >
        {/* Always there, so a screen reader hears it come and go. */}
        <div role="status">
          {item.waiting && (
            <Notice>
              <span className="inbox-waiting">
                <span className="busy-ring" aria-hidden="true" />
                <span>chiro is {WAITING[item.waiting]} What you change here stays.</span>
              </span>
            </Notice>
          )}
        </div>
        {item.opaque && <Notice>chiro can’t read this file. Check its folder and tier yourself.</Notice>}
        <div className="form-grid">
          <div className="field wide">
            <label htmlFor="file-folder">Folder</label>
            <FolderPicker id="file-folder" value={folder} onChange={setFolder} tree={tree} hints={hints} required newCategories />
            {s?.byRule?.folder && folder === s.folder && <ByRule name={s.byRule.folder} />}
            {ruleSaved && <Notice kind="ok" onClose={() => setRuleSaved(null)}>{`Saved the rule “${ruleSaved}”. It holds for new documents.`}</Notice>}
            {moved && !waitingFolder && !ruleSaved && (
              <div className="surface rule-offer">
                <p>
                  {s?.folder ? (
                    <>
                      {s.byRule?.folder ? `Your rule “${s.byRule.folder}”` : s.by ?? 'chiro'} suggested <FolderName path={s.folder} />.
                    </>
                  ) : (
                    'chiro found no folder.'
                  )}{' '}
                  Should letters like this always go to <FolderName path={folder} />?
                </p>
                <button type="button" className="small" onClick={() => setMaking(true)}>
                  Make a rule…
                </button>
              </div>
            )}
            {isNew && newCategory && !badCategory && (
              <p className="setting-help">
                {`Makes the category ${folderName(category)} too, in ${folderName(area)}.`}
              </p>
            )}
            {isNew && !badCategory && (
              <div className="new-folder-tier">
                <label htmlFor="file-new-tier">Tier of the new folder</label>
                <select id="file-new-tier" value={tier} onChange={(e) => setTier(e.target.value)}>
                  <option value="">{inherited ? `Inherited: ${tierName(inherited)}` : 'Inherited'}</option>
                  {tiers.map((t) => (
                    <option key={t} value={t} disabled={noEffect(t)}>
                      {tierName(t)}
                      {noEffect(t) && ' (no effect here)'}
                    </option>
                  ))}
                </select>
              </div>
            )}
          </div>
          {isNew && badCategory && (
            <div className="wide">
              <Notice kind="warn">
                The area “{area}” doesn’t exist. Enter the folder as “AREA/CATEGORY/NN.NN Name” with an area from your vault.
              </Notice>
            </div>
          )}
          <div className="field wide">
            <label htmlFor="file-title">Title</label>
            <input id="file-title" value={title} onChange={(e) => setTitle(e.target.value)} required />
            <FieldSource s={s} by={item.addedBy} field="title" value={title} onUse={setTitle} />
          </div>
          <label>
            Date
            <input type="date" value={date} onChange={(e) => setDate(e.target.value)} required />
          </label>
          <div className="field">
            <label htmlFor="file-correspondent">Correspondent</label>
            <SuggestInput
              id="file-correspondent"
              value={correspondent}
              onChange={setCorrespondent}
              terms={vocabulary?.correspondents ?? []}
              hint={(t) => t.folder && <span className="term-hint">{t.folder.split('/').pop()}</span>}
            />
            <FieldSource s={s} by={item.addedBy} field="correspondent" value={correspondent} onUse={setCorrespondent} />
          </div>
          <div className="field">
            <label htmlFor="file-type">Type</label>
            <SuggestInput id="file-type" value={type} onChange={setType} terms={vocabulary?.types ?? []} placeholder="invoice" />
            <FieldSource s={s} by={item.addedBy} field="type" value={type} onUse={setType} />
          </div>
          <div className="field wide">
            <label htmlFor="file-tags">Tags</label>
            <TagInput id="file-tags" tags={tags} onChange={setTags} terms={vocabulary?.tags ?? []} placeholder="finance/bank" />
            {s?.byRule?.tags && (
              <p className="field-source">
                Tags added by your rule <Link to={FILING}>{s.byRule.tags}</Link>.
              </p>
            )}
            {s?.classifier && s.classifier.tags.length > 0 && (
              <p className="field-source">
                {`The classifier added ${s.classifier.tags.join(', ')}${!s.client && s.tags.length > s.classifier.tags.length ? '; the others are chiro’s' : ''}.`}
              </p>
            )}
            {s?.client && s.client.tags.length > 0 && (
              <p className="field-source">{`${item.addedBy ?? 'The client'} added ${s.client.tags.join(', ')}.`}</p>
            )}
          </div>
          {error && (
            <div className="wide">
              <ErrorBox error={error} onClose={() => setError(null)} />
            </div>
          )}
          <p className="muted wide">
            It is filed as “{canonicalName(date, correspondent, title, item.doc.fileName)}”.
          </p>
        </div>
        {making && (
          <RuleDialog
            rule={ruleFrom(values)}
            doc={id}
            before={s?.byRule?.folder}
            onSaved={(name) => setRuleSaved(name)}
            onClose={() => setMaking(false)}
          />
        )}
        {/* Outside the grid: a grid item sticks only inside its own row. */}
        <ActionBar
          sticky
          start={
            <ConfirmButton label="Move to trash" title="Move it to the trash?" confirm="Move to trash" danger={false} disabled={busy || pageBusy} onConfirm={onTrash}>
            </ConfirmButton>
          }
        >
          <button className="primary" type="submit" aria-busy={busy} disabled={busy || badCategory || folder.trim() === ''}>
            {busy ? 'Filing…' : 'File it'}
          </button>
        </ActionBar>
      </form>
    </section>
  )
}

/**
 * Capture: paper photographed page by page with the phone's camera, or files from
 * this device, into the inbox, where chiro suggests a place as for a scan.
 */
function Capture({ onDone, onError }: { onDone: (message: string, id?: string | null) => void; onError: (e: string | null) => void }) {
  const camera = useRef<HTMLInputElement>(null)
  const files = useRef<HTMLInputElement>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [pages, setPages] = useState(keptPages)
  const [scanning, setScanning] = useState(false)

  function change(next: readonly ScanPage[]) {
    keepPages(next)
    setPages(next)
  }

  function photographed(list: FileList | null) {
    const photo = list?.[0]
    if (photo) {
      onError(null)
      change([...keptPages(), { id: Math.max(0, ...keptPages().map((p) => p.id)) + 1, photo, turns: 0, corners: null }])
      setScanning(true)
    }
    // So that the same photo picked again is a change.
    if (camera.current) camera.current.value = ''
  }

  async function addScan(): Promise<string | null> {
    try {
      const { name, content } = await scanFile(pages)
      const answer = await api.post<{ id?: string | null; message: string }>(`/api/inbox/upload?name=${encodeURIComponent(name)}`, content)
      change([])
      setScanning(false)
      onDone(answer.message, answer.id)
      return null
    } catch (e) {
      return message(e)
    }
  }

  async function upload(list: FileList | null) {
    if (!list || list.length === 0) return
    onError(null)
    const done: string[] = []
    let last: string | null | undefined
    for (const [i, file] of Array.from(list).entries()) {
      setBusy(`${i + 1}/${list.length}: ${file.name}`)
      try {
        const answer = await api.post<{ id?: string | null; message: string }>(
          `/api/inbox/upload?name=${encodeURIComponent(file.name || 'photo.jpg')}`,
          file,
        )
        done.push(answer.message)
        last = answer.id
      } catch (e) {
        onError(`${file.name}: ${message(e)}`)
      }
    }
    setBusy(null)
    if (files.current) files.current.value = ''
    if (done.length > 0) onDone(done.join(' '), last)
  }

  return (
    <>
      <button onClick={() => (pages.length > 0 ? setScanning(true) : camera.current?.click())} disabled={busy !== null}>
        <Icon name="camera" size={16} />
        Photo{pages.length > 0 ? ` (${pages.length})` : ''}
      </button>
      <button onClick={() => files.current?.click()} disabled={busy !== null}>
        <Icon name="plus" size={16} />
        {busy ? `Uploading ${busy}` : 'Add files'}
      </button>
      <input ref={camera} type="file" accept="image/*" capture="environment" hidden onChange={(e) => photographed(e.target.files)} />
      <input
        ref={files}
        type="file"
        multiple
        hidden
        onChange={(e) => void upload(e.target.files)}
      />
      {scanning && pages.length > 0 && (
        <ScanDialog
          pages={pages}
          onChange={change}
          onPhoto={() => camera.current?.click()}
          onAdd={addScan}
          onClose={() => setScanning(false)}
        />
      )}
    </>
  )
}

/** The owner's own filing rule that filled a field in. */
function ByRule({ name }: { name: string }) {
  return (
    <p className="field-source">
      By your rule <Link to={FILING}>{name}</Link>.
    </p>
  )
}

/**
 * Where a suggested field came from: a filing rule of the owner's, or, once the client that added the document gave it or the cloud
 * classifier answered it: “From the classifier; chiro said contract”, or chiro’s value kept
 * beside theirs, with a button that takes the other one. Nothing for a suggestion chiro made alone.
 */
function FieldSource({
  s,
  field,
  value,
  by,
  onUse,
}: {
  s?: Suggestion | null
  /** Who added the document, by name. */
  by?: string | null
  field: 'type' | 'title' | 'correspondent'
  value: string
  onUse: (value: string) => void
}) {
  const rule = field !== 'title' && s?.byRule?.[field]
  if (s && rule) return value === s[field] ? <ByRule name={rule} /> : null
  const given = s?.client?.[field]
  const said = given ?? s?.classifier?.[field]
  if (!s || !said) return null
  const who = given ? (by ?? 'the client') : 'the classifier'
  const Who = given ? (by ?? 'The client') : 'The classifier'
  const use = (other: string) =>
    value.trim() !== other && (
      <>
        {' '}
        <button type="button" className="link" onClick={() => onUse(other)}>
          Use “{other}”
        </button>
      </>
    )
  if (s[field] === said) {
    const rules = s.rules?.[field]
    return (
      <p className="field-source">
        From {who}{rules ? `; chiro said “${rules}”.` : '.'}
        {rules && use(rules)}
      </p>
    )
  }
  return (
    <p className="field-source">
      {field === 'type'
        ? `From chiro. ${Who} suggested “${said}”, which would be less strict.`
        : `From chiro. ${Who} suggested “${said}”.`}
      {use(said)}
    </p>
  )
}
