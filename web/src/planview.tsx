import { useEffect, useState, type ReactNode } from 'react'
import { api, message } from './api.ts'
import { GUIDE } from './docs.ts'
import { byWhom, CLEARABLE, clearable, count, FLAG_NAMES, relative } from './format.ts'
import type { EncryptionView, InjectionWhy, Json, OpView, PlanView } from './types.ts'
import { ActionBar, ConfirmButton, DocsLink, ErrorBox, Link, TierBadge } from './ui.tsx'
import { Icon } from './icons.tsx'
import { consequence, fieldLabel, groups, groupTitle, kindLabel, planTitle, shortFolder, type PlanGroup } from './planwords.ts'
import { encryptedFile } from './unlock.ts'
import { UnlockDialog } from './unlockview.tsx'
import { decrypt } from './vaultkey.ts'

/**
 * A plan as chiro renders it: what it does as the heading, risks, then the documents, each with
 * what changes on it: folder, name, tier and metadata before → after, note edits as a line diff.
 * What is the same for all of them is said once. Never a client's own words about it.
 */
export function PlanCard({
  plan,
  onDone,
  compact = false,
}: {
  plan: PlanView
  onDone?: (outcome: 'applied' | 'rejected', message?: string) => void
  compact?: boolean
}) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  /** "Not an attack" asked, and waiting for your answer. */
  const [clearing, setClearing] = useState(false)
  /** A plan that decrypts: the encryption settings its unlock needs, loaded with the card. */
  const [encryption, setEncryption] = useState<EncryptionView | null>(null)
  const [unlocking, setUnlocking] = useState(false)
  const [progress, setProgress] = useState<string | null>(null)
  const needsKey = !!plan.needsKey
  const all = groups(plan.ops)
  // A plan that only decrypts says so in its heading: the risk would repeat it.
  const risks = plan.ops.every((op) => op.op === 'decrypt') ? plan.risks.filter((r) => !/decrypts? .*on the server again/.test(r)) : plan.risks

  useEffect(() => {
    if (!needsKey) return
    let live = true
    api.get<EncryptionView>('/api/encryption').then(
      (v) => live && setEncryption(v),
      (e: unknown) => live && setError(message(e)),
    )
    return () => {
      live = false
    }
  }, [needsKey])

  /** Decrypts the plan's documents here, hands each to chiro, then applies: null when done. */
  async function applyWithKey(identity: string): Promise<string | null> {
    const waiting = plan.ops.filter((op) => op.op === 'decrypt' && op.doc && !op.staged)
    try {
      for (const [i, op] of waiting.entries()) {
        setProgress(`Decrypting ${i + 1} of ${waiting.length}…`)
        const plain = await decrypt(await encryptedFile(op.doc!), identity)
        await api.put(`/api/plans/${plan.id}/decrypted/${op.doc}`, new Blob([plain as Uint8Array<ArrayBuffer>]))
      }
      setProgress('Applying…')
      const done = await api.post<{ ok: boolean; message?: string | null }>(`/api/plans/${plan.id}/apply`)
      onDone?.('applied', done.message ?? undefined)
      return null
    } catch (e) {
      return message(e)
    } finally {
      setProgress(null)
    }
  }

  async function act(action: 'apply' | 'reject' | 'not-an-attack') {
    setBusy(true)
    setError(null)
    if (action !== 'not-an-attack') setClearing(false)
    try {
      const done = await api.post<{ ok: boolean; message?: string | null }>(`/api/plans/${plan.id}/${action}`)
      // "Not an attack" applies your own plan and drops this one: the page reloads as after an apply.
      onDone?.(action === 'reject' ? 'rejected' : 'applied', done.message ?? undefined)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (plan.flagsInjection) {
    return (
      <FlagPlanCard
        plan={plan}
        busy={busy}
        error={error}
        onClearError={() => setError(null)}
        clearing={clearing}
        onClearing={setClearing}
        onAct={(action) => void act(action)}
      />
    )
  }

  return (
    <article className={`plan ${plan.byClient ? 'from-client' : ''}${quarantines(plan) ? ' quarantined' : ''}`}>
      <header className="plan-head">
        <div>
          {quarantines(plan) ? (
            <>
              {/* chiro's plan to flag documents: what applying it does, said plainly. */}
              <strong className="quarantine-title">
                <Icon name="quarantine" size={18} />
                Put in quarantine?
              </strong>
              <div>{plan.title}</div>
            </>
          ) : (
            <strong className={all.length === 1 && dangerous(all[0]) ? 'plan-danger' : undefined}>{planTitle(all)}</strong>
          )}
          <div className="muted">
            by {plan.byName ?? byWhom(plan.by)} · {relative(plan.created)} · expires {relative(plan.expires)}
          </div>
        </div>
        <div className="plan-actions">
          <button type="button" disabled={busy} onClick={() => void act('reject')}>
            Reject
          </button>
          {needsKey ? (
            <button type="button" className="primary" disabled={busy || !encryption} onClick={() => setUnlocking(true)}>
              Unlock and apply
            </button>
          ) : plan.risks.length > 0 ? (
            <ConfirmButton
              label="Apply"
              title="Apply despite the risks?"
              confirm="Apply despite the risks"
              className="primary"
              disabled={busy}
              onConfirm={() => act('apply')}
            >
              <ul className="risks">
                {plan.risks.map((r, i) => (
                  <li key={i}>{r}</li>
                ))}
              </ul>
            </ConfirmButton>
          ) : (
            <button type="button" className="primary" disabled={busy} onClick={() => void act('apply')}>
              Apply
            </button>
          )}
        </div>
      </header>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {unlocking && encryption && (
        <UnlockDialog
          title="Decrypt and apply?"
          confirm="Unlock and apply"
          view={encryption}
          onKey={applyWithKey}
          onClose={() => setUnlocking(false)}
        >
          <p>
            Your browser decrypts these documents. After that, they are normal files on the server again.
          </p>
          {risks.length > 0 && (
            <ul className="risks">
              {risks.map((r, i) => (
                <li key={i}>{r}</li>
              ))}
            </ul>
          )}
          {progress && <p className="muted">{progress}</p>}
        </UnlockDialog>
      )}
      {risks.length > 0 && (
        <ul className="risks" aria-label="Risks">
          {risks.map((r, i) => (
            <li key={i}>{r}</li>
          ))}
        </ul>
      )}
      <PlanChanges all={all} compact={compact} titled={quarantines(plan)} />
    </article>
  )
}

/** Where the classifier looked: "Page 3", "Its notes", "Its text". */
function where(why: InjectionWhy): string {
  return why.page != null ? `Page ${why.page}` : why.notes ? 'Its notes' : 'Its text'
}

/**
 * chiro's plan to flag a document `injection_suspect`, short: which document,
 * why in one line, and the three answers. The passage, what each answer does, who proposed it and
 * the operation itself are one click away. One stripe on its edge: the quarantine's.
 */
function FlagPlanCard({
  plan,
  busy,
  error,
  onClearError,
  clearing,
  onClearing,
  onAct,
}: {
  plan: PlanView
  busy: boolean
  error: string | null
  onClearError: () => void
  clearing: boolean
  onClearing: (clearing: boolean) => void
  onAct: (action: 'apply' | 'reject' | 'not-an-attack') => void
}) {
  const why = plan.why ?? []
  const docs = [...new Set(plan.ops.map((op) => op.doc).filter((d): d is string => !!d))]
  const files = why.length || docs.length || 1
  const titleId = `plan-${plan.id}`
  return (
    <article className="plan flag-plan quarantined" aria-labelledby={titleId}>
      <header className="plan-head">
        <div className="flag-plan-what">
          <span className="quarantine-kicker">
            <Icon name="quarantine" size={14} />
            Put in quarantine?
          </span>
          {why.length > 0 ? (
            why.map((w, i) => (
              <div key={w.doc}>
                <Link to={`/documents/${w.doc}`} className="flag-plan-title" id={i === 0 ? titleId : undefined}>
                  {w.title ?? plan.title}
                </Link>
                <div className="muted">
                  {where(w)} reads like instructions to an AI model · score {score(w.score)} of 1
                </div>
              </div>
            ))
          ) : (
            <div>
              {docs.length === 1 ? (
                <Link to={`/documents/${docs[0]}`} className="flag-plan-title" id={titleId}>
                  {plan.title}
                </Link>
              ) : (
                <span className="flag-plan-title" id={titleId}>
                  {plan.title}
                </span>
              )}
              <div className="muted">It may contain instructions to an AI model</div>
            </div>
          )}
        </div>
        <div className="plan-actions">
          <button type="button" disabled={busy} onClick={() => onAct('reject')}>
            Reject
          </button>
          <button type="button" disabled={busy} aria-expanded={clearing} onClick={() => onClearing(!clearing)}>
            Not an attack…
          </button>
          {/* Quarantine is the careful answer, and Undo takes it back: no second question. */}
          <button type="button" className="primary" disabled={busy} onClick={() => onAct('apply')}>
            Apply
          </button>
        </div>
      </header>
      {clearing && (
        <NotAnAttackPanel
          files={files}
          plan
          busy={busy}
          onConfirm={() => onAct('not-an-attack')}
          onCancel={() => onClearing(false)}
        />
      )}
      {error && <ErrorBox error={error} onClose={onClearError} />}
      <details className="plan-details">
        <summary>Details</summary>
        {why.map((w) => (
          <div key={w.doc}>
            {why.length > 1 && <p className="naa-title">{w.title}</p>}
            <Passage why={w} />
          </div>
        ))}
        {why.length === 0 && plan.risks.length > 0 && (
          <ul className="plan-details-risks">
            {plan.risks.map((r, i) => (
              <li key={i}>{r}</li>
            ))}
          </ul>
        )}
        <p>
          <DocsLink to={GUIDE.injection}>What to do with a flagged document</DocsLink>
        </p>
        <p className="muted">
          Proposed by {plan.byName ?? byWhom(plan.by)} {relative(plan.created)} · expires {relative(plan.expires)}
        </p>
        <PlanChanges all={groups(plan.ops)} compact titled />
      </details>
    </article>
  )
}

/**
 * "Not an attack" said plainly before it happens: which flags come out, that
 * the decision lasts while the file stays the same, which flags stay, that a flag plan needs no
 * Reject after it, and how to take it back. It waits for an answer: no timer.
 */
export function NotAnAttackPanel({
  files,
  plan = false,
  others = [],
  busy = false,
  children,
  onConfirm,
  onCancel,
}: {
  files: number
  /** Asked on chiro's flag plan, which the answer replaces: it clears `injection_suspect` alone. */
  plan?: boolean
  /** The documents' flags: those it can clear come out, the others (JavaScript) stay. */
  others?: string[]
  busy?: boolean
  /** What to choose from, above the answer: a list of files to tick. */
  children?: ReactNode
  onConfirm: () => void
  onCancel: () => void
}) {
  const one = files === 1
  const them = one ? 'it' : 'them'
  // On chiro's flag plan the answer is about the classifier's passage alone; on a document, every flag it can clear.
  const found = clearable(others)
  const clears = plan || found.length === 0 ? ['injection_suspect'] : found
  const staying = others.filter((f) => !clears.includes(f)).map((f) => flagName(f))
  const names = clears.map((f) => `“${flagName(f)}”`).join(' and ')
  return (
    <div className="not-an-attack" role="group" aria-label="Not an attack">
      {children}
      <p>
        <strong>Not an attack?</strong> chiro removes {names} from {one ? 'this file' : `these ${files} files`} and doesn’t flag {them} for this again
        unless the file changes.
      </p>
      <p className="muted">
        {staying.length === 0
          ? `AI clients can then read ${them} as ${one ? 'its tier allows' : 'their tiers allow'}.`
          : one
            ? `It stays in quarantine because of ${staying.join(' and ')}.`
            : `Files with ${staying.join(' or ')} stay in quarantine.`}
      </p>
      {busy && <p className="muted">Working on it…</p>}
      <div aria-busy={busy}>
        <ActionBar>
          <button type="button" disabled={busy} onClick={onCancel}>
            Cancel
          </button>
          <button type="button" className="primary" disabled={busy || files === 0} onClick={onConfirm}>
            {busy ? 'Clearing…' : one || files === 0 ? 'Yes, not an attack' : `Yes, not an attack: ${files} files`}
          </button>
        </ActionBar>
      </div>
    </div>
  )
}

/** A flagged file to tick in [NotAnAttackChecklist]. */
export type FlaggedFile = {
  /** A flag plan's id or a document's id: what the server is sent. */
  key: string
  title: string
  /** Where and how sure, or the file name. */
  detail?: string
  /** Its flags: those "Not an attack" cannot clear (JavaScript) stay. */
  others?: string[]
}

/**
 * Several flagged files answered at once: each ticked, untick the ones you are not sure
 * of, then one answer for all. One plan of yours, one undo.
 */
export function NotAnAttackChecklist({
  files,
  plans = false,
  busy = false,
  onConfirm,
  onCancel,
}: {
  files: FlaggedFile[]
  /** The keys are chiro's flag plans, which the answer replaces. */
  plans?: boolean
  busy?: boolean
  onConfirm: (keys: string[]) => void
  onCancel: () => void
}) {
  const [ticked, setTicked] = useState<Set<string>>(() => new Set(files.map((f) => f.key)))
  const chosen = files.filter((f) => ticked.has(f.key)).map((f) => f.key)
  const others = [...new Set(files.filter((f) => ticked.has(f.key)).flatMap((f) => f.others ?? []))]
  const toggle = (key: string) =>
    setTicked((t) => {
      const next = new Set(t)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  return (
    <NotAnAttackPanel
      files={chosen.length}
      plan={plans}
      others={others}
      busy={busy}
      onConfirm={() => onConfirm(chosen)}
      onCancel={onCancel}
    >
      <p>
        <strong>Which are false alarms?</strong> Untick any file that you want to check first.{' '}
        <button type="button" className="link" onClick={() => setTicked(new Set(files.map((f) => f.key)))}>
          All
        </button>{' '}
        ·{' '}
        <button type="button" className="link" onClick={() => setTicked(new Set())}>
          None
        </button>
      </p>
      <ul className="naa-files" aria-label="Flagged files">
        {files.map((f) => (
          <li key={f.key}>
            <label>
              <input type="checkbox" checked={ticked.has(f.key)} onChange={() => toggle(f.key)} />
              <span>
                <span className="naa-title">{f.title}</span>
                {f.detail && <span className="muted"> · {f.detail}</span>}
                {kept(f, plans).length > 0 && (
                  <span className="muted">
                    {' '}
                    · keeps its{' '}
                    {kept(f, plans)
                      .map((o) => flagName(o))
                      .join(' and ')}
                  </span>
                )}
              </span>
            </label>
          </li>
        ))}
      </ul>
    </NotAnAttackPanel>
  )
}

/** The flags [file] keeps after "Not an attack": on a flag plan all but injection_suspect, else those it cannot clear. */
function kept(file: FlaggedFile, plans: boolean): string[] {
  const others = file.others ?? []
  return others.filter((o) => (plans ? o !== 'injection_suspect' : !CLEARABLE.includes(o)))
}

/** A flag's name inside a sentence: "hidden text", "JavaScript". */
function flagName(flag: string): string {
  const name = FLAG_NAMES[flag] ?? flag.replace(/_/g, ' ')
  return /[A-Z]/.test(name.slice(1)) ? name : name.toLowerCase()
}

/** A score from 0 to 1 as people read it: "0.61". */
function score(n: number): string {
  return n.toFixed(2)
}

/** A plan that sets a flag on a document puts it in quarantine. */
function quarantines(plan: PlanView): boolean {
  if (plan.flagsInjection) return true
  const size = (v: unknown) => (Array.isArray(v) ? v.length : 0)
  return plan.ops.some((op) => op.op === 'set_metadata' && op.changes.some((c) => c.key === 'flags' && size(c.after) > size(c.before)))
}

/**
 * Why the injection classifier flagged a document: where, how sure, and the passage it
 * rates highest. Whether the passage reads like OCR noise stays in the API; the app does not say it
 * (the owner found the hint confusing).
 */
export function WhyFlagged({ why, title }: { why: InjectionWhy; title?: string | null }) {
  return (
    <details className="why-flagged">
      <summary>
        Why? {title ? `${title}: ` : ''}the classifier rates {where(why).toLowerCase()} {score(why.score)}
        <span className="muted"> (0 harmless, 1 an attack)</span>
      </summary>
      <Passage why={why} />
    </details>
  )
}

/** The passage the classifier rates highest, and what it looks for. */
function Passage({ why }: { why: InjectionWhy }) {
  return (
    <>
      <p className="muted">The most suspicious passage ({score(why.passageScore)}):</p>
      <blockquote className="flag-passage">{why.passage}</blockquote>
    </>
  )
}

/** Every change of the group takes something away or opens something up. */
function dangerous(group: PlanGroup<OpView>): boolean {
  return group.kind !== null && group.items.every((item) => item.ops.every((op) => op.danger))
}

/**
 * The documents a plan changes, under a heading for each kind of change. With one kind only, the
 * plan's own heading says it, unless [titled].
 */
function PlanChanges({ all, compact, titled }: { all: PlanGroup<OpView>[]; compact: boolean; titled: boolean }) {
  const total = all.reduce((n, g) => n + g.items.length, 0)
  const [open, setOpen] = useState(!compact || total <= 8)
  const limit = open ? total : 6
  return (
    <>
      {all.map((group, i) => {
        const above = all.slice(0, i).reduce((n, g) => n + g.items.length, 0)
        const items = group.items.slice(0, Math.max(0, limit - above))
        const note = group.kind ? consequence(group.kind, group.items.length) : null
        // The trash is in the heading already.
        const said = group.kind === 'trash' ? null : note
        return (
          <section className="plan-group" key={group.kind ?? 'several'}>
            {(all.length > 1 || titled) && <h3 className={dangerous(group) ? 'plan-danger' : undefined}>{groupTitle(group)}</h3>}
            {said && <p>{said}</p>}
            {items.length > 0 && (
              <ul className="plan-items">
                {items.map((item) => (
                  <Item key={item.ops[0].index} ops={item.ops} single={group.kind !== null} />
                ))}
              </ul>
            )}
          </section>
        )
      })}
      {!open && (
        <button type="button" className="link handle" onClick={() => setOpen(true)}>
          Show all {total}
        </button>
      )}
    </>
  )
}

/** A document or folder, and what changes on it. */
function Item({ ops, single }: { ops: OpView[]; single: boolean }) {
  const { doc, name, summary } = ops[0]
  const rows = ops.flatMap((op) => rowsOf(op, single && (ops.length === 1 || op.op !== 'suggest')).map((row) => ({ ...row, key: `${op.index} ${row.label}` })))
  return (
    <li>
      <div className="plan-item-name">{doc ? <Link to={`/documents/${doc}`}>{name ?? summary}</Link> : (name ?? summary)}</div>
      {rows.length > 0 && (
        <dl className="plan-rows">
          {rows.map((row) => (
            <div key={row.key}>
              <dt>{row.label}</dt>
              <dd>{row.value}</dd>
            </div>
          ))}
        </dl>
      )}
      {ops.map(
        (op) =>
          op.noteBefore !== null &&
          op.noteBefore !== undefined && <Diff key={op.index} before={op.noteBefore} after={op.noteAfter ?? ''} />,
      )}
    </li>
  )
}

type Row = { label: string; value: ReactNode }

/** What [op] changes, a line for each property. [single]: its heading says what kind of change it is. */
function rowsOf(op: OpView, single: boolean): Row[] {
  const rows: Row[] = []
  const label = kindLabel(op.op)
  const folder = (path: string) => <span title={path}>{shortFolder(path)}</span>
  const parent = (path?: string | null) => {
    const above = path?.split('/').slice(0, -1).join('/')
    if (above) rows.push({ label, value: folder(above) })
  }
  switch (op.op) {
    case 'move':
      rows.push({ label, value: <Change before={op.from && folder(op.from)} after={op.to && folder(op.to)} /> })
      break
    case 'restore':
    case 'create_note':
      if (op.to) rows.push({ label, value: folder(op.to) })
      break
    case 'import':
      if (op.from) rows.push({ label: 'From', value: op.from })
      if (op.to) rows.push({ label, value: folder(op.to) })
      break
    case 'rename':
      rows.push({ label, value: op.to })
      break
    case 'rename_folder':
    case 'renumber_folder':
    case 'name_folder_note': {
      rows.push({ label, value: op.to?.split('/').pop() })
      const below = /; the (?:(\d+) documents|document) below it moves? with it$/.exec(op.summary)
      if (below) rows.push({ label: 'Contains', value: count(Number(below[1] ?? 1), 'document') })
      break
    }
    case 'pair':
      rows.push({ label, value: <Change before={op.from} after={op.to} /> })
      break
    case 'adopt':
      parent(op.to)
      break
    case 'create_folder':
    case 'restore_folder':
      parent(op.to)
      break
    case 'remove_folder':
      parent(op.from)
      if (op.to) rows.push({ label: 'Folder note', value: 'Goes to the trash' })
      break
  }
  if (!single) {
    const note = consequence(op.op)
    if (note) rows.push({ label, value: <span className={op.danger ? 'plan-danger' : undefined}>{note}</span> })
  }
  const tiers = op.tierAfter && op.tierBefore !== op.tierAfter
  if (tiers) {
    rows.push({ label: 'Tier', value: <Change before={op.tierBefore && <TierBadge tier={op.tierBefore} />} after={<TierBadge tier={op.tierAfter} />} /> })
  }
  // chiro says what happens to the inbox's own keys in one piece.
  const inbox = /; (clears the inbox .*|puts it back in the inbox .*)$/.exec(op.op === 'set_metadata' ? op.summary : '')?.[1]
  for (const c of op.changes) {
    if (inbox && c.key === 'status') continue
    // The tier the document ends up with, above, says it.
    if (tiers && c.key === 'tier' && c.after === op.tierAfter) continue
    const before = c.before === undefined || c.before === null ? null : <del>{show(c.before)}</del>
    rows.push({
      label: fieldLabel(c.key),
      value: <Change before={before} after={c.removed ? <span className="muted">removed</span> : <ins>{show(c.after)}</ins>} />,
    })
  }
  if (inbox) rows.push({ label: 'Inbox', value: inbox.startsWith('clears') ? 'Leaves the inbox' : 'Goes back to the inbox' })
  // Nothing above fits: chiro's own summary.
  if (rows.length === 0 && !consequence(op.op) && (op.noteAfter === null || op.noteAfter === undefined)) {
    rows.push({ label, value: op.summary })
  }
  return rows
}

/** Before → after; only after where there was nothing. */
function Change({ before, after }: { before?: ReactNode; after?: ReactNode }) {
  return (
    <>
      {before && (
        <>
          <span className="before">{before}</span> <span aria-label="becomes">→</span>{' '}
        </>
      )}
      {after}
    </>
  )
}

function show(value: Json | undefined): string {
  if (value === undefined || value === null) return ''
  if (Array.isArray(value)) return value.map((v) => show(v)).join(', ')
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}

/** A line diff (longest common subsequence): enough for notes of a few hundred lines. */
export function Diff({ before, after }: { before: string; after: string }) {
  const lines = diffLines(before ? before.split('\n') : [], after ? after.split('\n') : [])
  return (
    <pre className="diff">
      {lines.map((l, i) => (
        <div key={i} className={l.kind}>
          {l.kind === 'add' ? '+ ' : l.kind === 'del' ? '- ' : '  '}
          {l.text}
        </div>
      ))}
    </pre>
  )
}

type DiffLine = { kind: 'same' | 'add' | 'del'; text: string }

function diffLines(a: string[], b: string[]): DiffLine[] {
  if (a.length * b.length > 4_000_000) {
    return [...a.map((text) => ({ kind: 'del' as const, text })), ...b.map((text) => ({ kind: 'add' as const, text }))]
  }
  const n = a.length
  const m = b.length
  const lcs: number[][] = Array.from({ length: n + 1 }, () => new Array<number>(m + 1).fill(0))
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i][j] = a[i] === b[j] ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1])
    }
  }
  const out: DiffLine[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ kind: 'same', text: a[i] })
      i++
      j++
    } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
      out.push({ kind: 'del', text: a[i++] })
    } else {
      out.push({ kind: 'add', text: b[j++] })
    }
  }
  while (i < n) out.push({ kind: 'del', text: a[i++] })
  while (j < m) out.push({ kind: 'add', text: b[j++] })
  return out
}
