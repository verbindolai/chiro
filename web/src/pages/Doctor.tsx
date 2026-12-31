import { useEffect, useState, type ReactNode } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { DOCTOR, RESTORING } from '../docs.ts'
import { asks, covered, folderName, nameOf, noteLine, verdict, wordsFor } from '../doctorwords.ts'
import { count, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { PlanCard } from '../planview.tsx'
import { HiddenText, Scripts } from '../quarantine.tsx'
import { navigate } from '../router.ts'
import { Thumb } from '../thumbs.tsx'
import type { DocDetail, DoctorDocument, DoctorFinding, DoctorKind, DoctorReport, DoctorRunning, DoctorState, PdfFindings, PlanView } from '../types.ts'
import { ConfirmDialog, Copy, DocsLink, Empty, ErrorBox, FoldRow, FolderName, Link, Loading, Notice, PageHeader, StateHead } from '../ui.tsx'

/** How many findings of a kind get a row each; more are one row that opens. */
const APART = 3
/** How many places a row lists before "Show all". */
const SHOWN = 25

/** Sends something to the server that ends in a new check, and shows where that stands. */
type Send = (path: string, body?: unknown) => Promise<string | null>

/**
 * The doctor: the vault checked against its format, as `chiro doctor` does it. First the verdict,
 * then what to fix, what only the owner can decide, and folded what needs nothing. The last check
 * stays until the next; one runs at a time, can be cancelled, and runs by itself once a day.
 */
export default function Doctor() {
  const doctor = useLoad(() => api.get<DoctorState>('/api/doctor'), [])
  const [state, setState] = useState<DoctorState | null>(null)
  const [error, setError] = useState<string | null>(null)
  const current = state ?? doctor.data ?? null
  const running = current?.running ?? null

  // While a check runs, ask how far it is; when it ends, the page shows its report.
  useEffect(() => {
    if (!running) return
    const timer = window.setInterval(() => {
      api.get<DoctorState>('/api/doctor').then((next) => {
        setState(next)
        if (!next.running) window.dispatchEvent(new Event(CHANGED))
      }, () => undefined)
    }, 1000)
    return () => window.clearInterval(timer)
  }, [running])

  const [busy, run] = useFlight()
  const send: Send = async (path, body) => {
    try {
      setState(await api.post<DoctorState>(path, body))
      return null
    } catch (e) {
      return message(e)
    }
  }
  const act = (path: string) => run(async () => setError(await send(path)))
  // After a plan the last report is out of date: check again. One that runs already will do.
  const recheck = () => {
    window.dispatchEvent(new Event(CHANGED))
    void send('/api/doctor/run')
  }

  const last = current?.last ?? null
  return (
    <>
      <PageHeader title="Doctor" docs={DOCTOR}>
        {current && !running && (
          <button type="button" disabled={busy} onClick={() => void act('/api/doctor/run')}>
            Check now
          </button>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {doctor.error && <ErrorBox error={doctor.error} onRetry={doctor.reload} />}
      {!current && !doctor.error && <Loading />}
      {current?.failed && !running && <Notice kind="error">The last check failed: {current.failed}</Notice>}
      {running && <Progress running={running} onCancel={() => void act('/api/doctor/cancel')} />}
      {current && !last && !running && <Empty icon="doctor">No check yet.</Empty>}
      {last && !running && <Verdict report={last} />}
      {last && <Findings report={last} send={send} recheck={recheck} />}
    </>
  )
}

function Verdict({ report }: { report: DoctorReport }) {
  const { ok, title } = verdict(report.kinds)
  const { total, where } = covered(report)
  return (
    <StateHead
      icon={ok ? 'check' : 'alert'}
      kind={ok ? 'ok' : 'bad'}
      title={title}
      line={
        <>
          {total} <span title={report.finished}>{relative(report.finished)}</span>
          {where && `: ${where}`}
          {!report.tiers && '. Tiers were not checked, because chiro can’t read policies.yaml'}
        </>
      }
    />
  )
}

function Findings({ report, send, recheck }: { report: DoctorReport; send: Send; recheck: () => void }) {
  const open = report.kinds.filter(asks)
  const notes = report.kinds.filter((k) => !asks(k))
  const kept = report.kept ?? []
  const ignored = report.ignored ?? []
  const quiet = notes.reduce((n, k) => n + k.findings.length, 0) + kept.length + ignored.length + report.repairs.length
  return (
    <>
      {(['fix', 'decide'] as const).map((group) => {
        const kinds = open.filter((k) => wordsFor(k).group === group)
        if (kinds.length === 0) return null
        const total = kinds.reduce((n, k) => n + k.findings.length, 0)
        return (
          <section key={group} className="panel" aria-labelledby={`doctor-${group}`}>
            <h2 id={`doctor-${group}`}>
              {group === 'fix' ? 'Fix this first' : 'For you to decide'} ({total})
            </h2>
            <ul className="fold-list doctor-list">
              {kinds.flatMap((k) =>
                // One plan marks every PDF, so they are always one row.
                k.findings.length > APART || (k.code === 'flags_missing' && k.findings.length > 1)
                  ? [<Many key={k.code} kind={k} send={send} recheck={recheck} />]
                  : k.findings.map((f) => <One key={`${k.code}:${f.path}`} kind={k} finding={f} send={send} recheck={recheck} />),
              )}
            </ul>
          </section>
        )
      })}
      {quiet > 0 && (
        <details className="panel">
          <summary>{count(quiet, 'note')}, nothing to do</summary>
          <ul className="fold-list doctor-list">
            {notes.map((k) => (
              <FoldRow key={k.code} icon="info" name={noteLine(k)} main={`${noteLine(k)} (${k.findings.length})`}>
                <Places findings={k.findings} />
                <p className="muted">
                  <Prose text={k.action} />
                </p>
              </FoldRow>
            ))}
            {kept.length > 0 && (
              <FoldRow icon="fileText" name="the documents you keep more than once" main={`Documents you keep more than once (${kept.length})`}>
                <ul className="doctor-places">
                  {kept.map((f) => (
                    <Kept key={f.path} finding={f} send={send} />
                  ))}
                </ul>
              </FoldRow>
            )}
            {ignored.length > 0 && (
              <FoldRow icon="eye" name="the hidden content you ignore" main={`PDFs whose hidden content you ignore (${ignored.length})`}>
                <ul className="doctor-places">
                  {ignored.map((f) => (
                    <Ignored key={f.path} finding={f} send={send} />
                  ))}
                </ul>
              </FoldRow>
            )}
            {report.repairs.length > 0 && (
              <FoldRow icon="check" name="what chiro repairs" main={`chiro repairs these by itself (${report.repairs.length})`}>
                <ul className="doctor-places">
                  {report.repairs.map((r) => (
                    <li key={r} className="muted break">
                      {r}
                    </li>
                  ))}
                </ul>
              </FoldRow>
            )}
          </ul>
        </details>
      )}
    </>
  )
}

/** One finding as a row: what is wrong, what that means, the way out, and folded where exactly. */
function One({ kind, finding, send, recheck }: { kind: DoctorKind; finding: DoctorFinding; send: Send; recheck: () => void }) {
  const words = wordsFor(kind)
  const title = words.one(finding)
  const { action, notice } = useAnswer(kind, finding, send, recheck)
  return (
    <FoldRow
      icon={words.icon}
      tone={words.group === 'fix' ? 'bad' : 'warn'}
      name={title}
      main={
        <>
          <strong>{title}</strong>
          <div className="muted">{words.line(finding)}</div>
        </>
      }
      action={action}
      notice={notice}
    >
      <Places findings={[finding]} />
      {/* The row says it already. */}
      {kind.code !== 'flags_missing' && (
        <p className="muted">
          <Prose text={kind.action} />
        </p>
      )}
    </FoldRow>
  )
}

/** Many findings of one kind as one row, each with its own way out inside. */
function Many({ kind, send, recheck }: { kind: DoctorKind; send: Send; recheck: () => void }) {
  const words = wordsFor(kind)
  const [all, setAll] = useState(false)
  const shown = all ? kind.findings : kind.findings.slice(0, SHOWN)
  const title = words.many(kind.findings.length)
  // What answers all of them at once stands on the row; the rest on each finding.
  const together = kind.code === 'flags_missing' || kind.code === 'not_encrypted' || kind.code === 'encryption_key'
  const { action, notice } = useAnswer(kind, kind.findings[0], send, recheck)
  return (
    <FoldRow
      icon={words.icon}
      tone={words.group === 'fix' ? 'bad' : 'warn'}
      name={title}
      main={
        <>
          <strong>{title}</strong>
          {together && <div className="muted">{words.line(kind.findings[0])}</div>}
        </>
      }
      action={together ? action : undefined}
      notice={together ? notice : undefined}
    >
      {/* The row says it already. */}
      {kind.code !== 'flags_missing' && (
        <p className="muted">
          <Prose text={kind.action} />
        </p>
      )}
      {kind.code === 'flags_missing' ? (
        <ul className="doctor-places">
          {shown.map((f) => (
            <li key={f.path} className="doctor-place-row">
              <div>
                <Place finding={f} />
              </div>
              <Ignore finding={f} send={send} />
            </li>
          ))}
        </ul>
      ) : together ? (
        <Places findings={shown} />
      ) : (
        <ul className="doctor-places">
          {shown.map((f) => (
            <Item key={f.path} kind={kind} finding={f} send={send} recheck={recheck} />
          ))}
        </ul>
      )}
      {kind.findings.length > shown.length && (
        <button type="button" className="link handle" onClick={() => setAll(true)}>
          Show all {kind.findings.length}
        </button>
      )}
    </FoldRow>
  )
}

function Item({ kind, finding, send, recheck }: { kind: DoctorKind; finding: DoctorFinding; send: Send; recheck: () => void }) {
  const { action, notice } = useAnswer(kind, finding, send, recheck)
  return (
    <li>
      <Place finding={finding} />
      {action}
      {notice}
    </li>
  )
}

/** The way out of a finding: its buttons, and the plan or refusal that came of them. */
function useAnswer(
  kind: DoctorKind,
  finding: DoctorFinding,
  send: Send,
  recheck: () => void,
): { action: ReactNode; notice: ReactNode } {
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState<'backup' | 'mine' | 'compare' | null>(null)
  const [busy, run] = useFlight()

  async function propose(path: string, body?: unknown): Promise<string | null> {
    try {
      setPlan(await api.post<PlanView>(path, body))
      window.dispatchEvent(new Event(CHANGED))
      return null
    } catch (e) {
      return message(e)
    }
  }
  const ask = (path: string, body?: unknown) => run(async () => setError(await propose(path, body)))
  const close = () => setAsking(null)
  const id = finding.document

  let action: ReactNode = null
  switch (kind.code) {
    case 'hash_mismatch':
      action = (
        <div className="doctor-actions">
          {finding.damaged && id && (
            <button type="button" className="ghost" onClick={() => setAsking('mine')}>
              The change was mine…
            </button>
          )}
          <button type="button" className="primary" onClick={() => setAsking('backup')}>
            Find it in a backup…
          </button>
        </div>
      )
      break
    case 'encrypted_file':
      action = (
        <button type="button" onClick={() => setAsking('backup')}>
          Find it in a backup…
        </button>
      )
      break
    case 'encryption_key':
    case 'not_encrypted':
      action = (
        <Link to="/encryption" className="button">
          Open Encryption
        </Link>
      )
      break
    case 'duplicate_content':
      if ((finding.copies?.length ?? 0) > 1 && finding.copies!.every((c) => c.id)) {
        action = (
          <button type="button" onClick={() => setAsking('compare')}>
            Compare…
          </button>
        )
      }
      break
    case 'tier_loosening':
      if (id) {
        action = (
          <button type="button" disabled={busy} onClick={() => void ask(`/api/documents/${id}/edit`, { tier: '' })}>
            Remove the setting…
          </button>
        )
      }
      break
    case 'flags_missing':
      action = (
        <div className="doctor-actions">
          {kind.findings.length === 1 && <Ignore finding={finding} send={send} />}
          <button type="button" disabled={busy} onClick={() => void ask('/api/doctor/flags')}>
            Mark {kind.findings.length > 1 ? 'them' : 'it'}…
          </button>
        </div>
      )
      break
  }
  if (!action) {
    const to = linkOf(finding)
    if (to) {
      action = (
        <Link to={to} className="button">
          {id ? 'Open' : 'Open folder'}
        </Link>
      )
    }
  }

  const name = nameOf(finding)
  const notice = (
    <>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {plan && (
        <PlanCard
          plan={plan}
          onDone={(outcome) => {
            setPlan(null)
            if (outcome === 'applied') recheck()
            else window.dispatchEvent(new Event(CHANGED))
          }}
        />
      )}
    </>
  )
  // Beside the buttons: a dialog is no part of the row's text.
  const dialogs = (
    <>
      {asking === 'backup' && (
        <ConfirmDialog
          title={`Bring back ${name}`}
          confirm="Open Backups"
          onConfirm={async () => {
            navigate('/backups')
            return null
          }}
          onClose={close}
        >
          <p>Restore this file from a snapshot made before it changed, and put it in the same place:</p>
          <p>
            <code className="break">{finding.path}</code> <Copy text={finding.path} />
          </p>
          <p className="muted">
            At the next check, chiro compares it with the checksum in its notes. <DocsLink to={RESTORING}>How to restore a file</DocsLink>
          </p>
        </ConfirmDialog>
      )}
      {asking === 'mine' && (
        <ConfirmDialog
          title="Was the change yours?"
          confirm="Take the file as it is"
          onConfirm={() => send(`/api/doctor/changes/${id}/accept`)}
          onClose={close}
        >
          <p>
            Open <Link to={`/documents/${id}`}>{name}</Link> first and look at every page. chiro then takes the file as it is now,
            and can’t tell any more that it was damaged.
          </p>
        </ConfirmDialog>
      )}
      {asking === 'compare' && (
        <Compare
          copies={finding.copies!}
          onKeep={() => send('/api/doctor/keep', { documents: finding.copies!.map((c) => c.id) })}
          onTrash={(doc) => propose(`/api/documents/${doc.id}/trash`)}
          onClose={close}
        />
      )}
    </>
  )
  return {
    action: action && (
      <>
        {action}
        {dialogs}
      </>
    ),
    notice: error || plan ? notice : null,
  }
}

/** Equal documents side by side: trash one of them, or keep them all. */
function Compare({
  copies,
  onKeep,
  onTrash,
  onClose,
}: {
  copies: DoctorDocument[]
  onKeep: () => Promise<string | null>
  onTrash: (doc: DoctorDocument) => Promise<string | null>
  onClose: () => void
}) {
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const details = useLoad(
    () => Promise.all(copies.map((c) => api.get<DocDetail>(`/api/documents/${c.id}`))),
    [copies.map((c) => c.id).join()],
  )
  return (
    <ConfirmDialog
      wide
      title={copies.length > 2 ? `The same document ${copies.length} times` : 'The same document twice'}
      confirm={copies.length > 2 ? 'Keep all' : 'Keep both'}
      onConfirm={onKeep}
      onClose={onClose}
    >
      <p>The files are identical, byte for byte: they have the same SHA-256 checksum. Only the folder and the notes can differ.</p>
      {details.error && <ErrorBox error={details.error} onRetry={details.reload} />}
      {!details.data && !details.error && <Loading />}
      {details.data && (
        <div className="doctor-compare">
          <Thumb doc={details.data[0].doc} width={120} />
          <ul>
            {details.data.map(({ doc }, i) => (
              <li key={doc.id} className="row">
                <div>
                  <FolderName path={doc.folder} />
                  <div>
                    <Link to={`/documents/${doc.id}`}>{doc.title}</Link>
                  </div>
                  <div className="muted">
                    {[doc.date && formatDate(doc.date), doc.correspondent, doc.filed && `filed ${formatDate(doc.filed.slice(0, 10))}`]
                      .filter(Boolean)
                      .join(', ')}
                  </div>
                  {copies[i]?.sha256 && (
                    <div className="muted small">
                      SHA-256 <code className="break">{copies[i].sha256}</code>
                    </div>
                  )}
                </div>
                <button
                  type="button"
                  disabled={busy}
                  onClick={() =>
                    void run(async () => {
                      const problem = await onTrash({ id: doc.id, path: doc.path, title: doc.title })
                      if (problem) setError(problem)
                      else onClose()
                    })
                  }
                >
                  Trash this one…
                </button>
              </li>
            ))}
          </ul>
        </div>
      )}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </ConfirmDialog>
  )
}

/**
 * Ignores a PDF's hidden content, after the owner has read it: the doctor stops listing the file
 * while it stays the same.
 */
function Ignore({ finding, send }: { finding: DoctorFinding; send: Send }) {
  const [asking, setAsking] = useState(false)
  const [done, setDone] = useState(false)
  const flags = finding.flags ?? []
  if (!finding.document || flags.length === 0) return null
  // The check that takes it off the list may still run.
  if (done) return <span className="muted">Ignored</span>
  return (
    <>
      <button type="button" className="ghost" onClick={() => setAsking(true)}>
        Ignore…
      </button>
      {asking && (
        <IgnoreDialog
          finding={finding}
          onConfirm={async () => {
            const problem = await send('/api/doctor/hidden', { document: finding.document })
            if (!problem) setDone(true)
            return problem
          }}
          onClose={() => setAsking(false)}
        />
      )}
    </>
  )
}

function IgnoreDialog({ finding, onConfirm, onClose }: { finding: DoctorFinding; onConfirm: () => Promise<string | null>; onClose: () => void }) {
  const hidden = useLoad(() => api.get<PdfFindings>(`/api/doctor/hidden/${finding.document}`), [finding.document])
  const flags = finding.flags ?? []
  const script = flags.includes('javascript')
  const text = flags.some((f) => f !== 'javascript')
  return (
    <ConfirmDialog title={`Ignore ${text ? 'what is hidden' : 'the JavaScript'} in ${nameOf(finding)}?`} confirm="Ignore" onConfirm={onConfirm} onClose={onClose}>
      {flags.includes('injection_suspect') && (
        <Notice kind="warn">Something in this PDF reads like instructions to an AI model. Ignore it only if you know why it is there.</Notice>
      )}
      {hidden.error && <ErrorBox error={hidden.error} onRetry={hidden.reload} />}
      {!hidden.data && !hidden.error && <Loading />}
      {text && hidden.data?.hidden && hidden.data.hidden.length > 0 && <HiddenText pdf={hidden.data} open />}
      {script && hidden.data && <Scripts pdf={hidden.data} open />}
      {script && <p>chiro never runs scripts in a PDF. Another PDF viewer might, so ignore them only if they look harmless.</p>}
      <p>The doctor stops asking about this PDF until the file changes. You can take it back under the notes on this page.</p>
      <p className="muted">
        For AI clients nothing changes: they read the document as its tier allows
        {text ? ', and chiro always leaves the hidden text out.' : '.'}
      </p>
    </ConfirmDialog>
  )
}

/** A PDF whose hidden content the owner ignores, and the way back. */
function Ignored({ finding, send }: { finding: DoctorFinding; send: Send }) {
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  return (
    <li>
      <Place finding={finding} />
      <button
        type="button"
        className="link handle"
        disabled={busy}
        onClick={() => void run(async () => setError(await send('/api/doctor/hidden', { document: finding.document, ignore: false })))}
      >
        Ask again
      </button>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </li>
  )
}

/** Documents the owner keeps more than once, and the way back. */
function Kept({ finding, send }: { finding: DoctorFinding; send: Send }) {
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const copies = finding.copies ?? []
  return (
    <li>
      {nameOf(finding)}
      <div className="muted">{copies.map((c) => folderName(c.path)).join(', ')}</div>
      <button
        type="button"
        className="link handle"
        disabled={busy}
        onClick={() =>
          void run(async () => setError(await send('/api/doctor/keep', { documents: copies.map((c) => c.id), keep: false })))
        }
      >
        Ask again
      </button>
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
    </li>
  )
}

function Places({ findings }: { findings: DoctorFinding[] }) {
  const [all, setAll] = useState(false)
  const shown = all ? findings : findings.slice(0, SHOWN)
  return (
    <>
      <ul className="doctor-places">
        {shown.map((f) => (
          <li key={f.path}>
            <Place finding={f} />
          </li>
        ))}
      </ul>
      {findings.length > shown.length && (
        <button type="button" className="link handle" onClick={() => setAll(true)}>
          Show all {findings.length}
        </button>
      )}
    </>
  )
}

/** Where a finding is, each copy of a duplicate for itself, and what the check said exactly. */
function Place({ finding }: { finding: DoctorFinding }) {
  if (finding.copies?.length) {
    return (
      <>
        {finding.copies.map((c) => (
          <div key={c.path}>
            <Where path={c.path} document={c.id} />
          </div>
        ))}
      </>
    )
  }
  return (
    <>
      <Where path={finding.path} document={finding.document} />
      <div className="muted break">{finding.found ?? finding.message}</div>
    </>
  )
}

const STEPS: Record<string, string> = {
  queued: 'Waiting to start',
  structure: 'Reading what the last scan found',
  schemas: 'Checking notes, schemas and tiers',
  numbers: 'Looking for gaps in the numbers',
  pdfs: 'Checking PDFs for hidden content',
}

function Progress({ running, onCancel }: { running: DoctorRunning; onCancel: () => void }) {
  const pct = running.total > 0 ? Math.round((100 * running.done) / running.total) : 0
  return (
    <StateHead
      icon="doctor"
      kind="off"
      title={running.trigger === 'schedule' ? 'The daily check runs' : 'Checking…'}
      line={
        <>
          {STEPS[running.step] ?? running.step}
          {running.total > 0 && ` (${running.done} of ${running.total})`}
          {running.total > 0 && (
            <div className="progress" role="progressbar" aria-label="Check" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100}>
              <span style={{ width: `${pct}%` }} />
            </div>
          )}
        </>
      }
    >
      <button type="button" disabled={running.cancelling} onClick={onCancel}>
        {running.cancelling ? 'Cancelling…' : 'Cancel'}
      </button>
    </StateHead>
  )
}

/** Text with `names` in backticks, as code. */
function Prose({ text }: { text: string }) {
  return <>{text.split('`').map((part, i) => (i % 2 === 1 ? <code key={i}>{part}</code> : part))}</>
}

/** A document's page, a folder in the Vault, or the path as it is. */
function Where({ path, document }: { path: string; document?: string | null }) {
  const to = linkOf({ path, document })
  if (!to) return <code className="break">{path}</code>
  return (
    <Link to={to} className="break">
      {path}
    </Link>
  )
}

function linkOf({ path, document }: { path: string; document?: string | null }): string | null {
  if (document) return `/documents/${document}`
  const folder = folderOf(path)
  return folder ? `/vault?folder=${encodeURIComponent(folder)}` : null
}

/** The folder of the Vault a path names: itself when it is a folder of the filed area, else the one it lies in. */
function folderOf(path: string): string | null {
  if (path.startsWith('.') || path.startsWith('00-09') || !/^\d0-\d9 /.test(path)) return null
  const last = path.split('/').pop() ?? ''
  return /\.[a-z0-9]{1,5}$/i.test(last) ? path.split('/').slice(0, -1).join('/') : path
}
