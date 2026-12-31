import { useEffect, useRef, useState } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { ApprovalDocs, Payload } from '../approval-docs.tsx'
import { arrive, cards, EMPTY_DESK, hourWith, notAnswered, tick, waits } from '../approvals.ts'
import { GUIDE } from '../docs.ts'
import { count, relative } from '../format.ts'
import { useLoad, useRefresh } from '../hooks.ts'
import type { ApprovalView, HourView } from '../types.ts'
import { ActionBar, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/**
 * Clients' requests for documents that wait for you: exactly what would leave, and your decision. Several
 * of one client stand in one card, each with a tick.
 */
export default function Requests() {
  const requests = useLoad(() => api.get<ApprovalView[]>('/api/approvals'), [])
  const hours = useLoad(() => api.get<HourView[]>('/api/approvals/hours'), [])
  const reload = useRef(() => {})
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [desk, setDesk] = useState(EMPTY_DESK)
  // Before the page shows a new list, not after: no request is ticked for a moment that should not be.
  const [listed, setListed] = useState<ApprovalView[]>([])
  const all = requests.data ?? listed
  if (all !== listed) {
    setListed(all)
    setDesk(arrive(desk, all))
  }
  const pending = all.filter(waits)
  const decided = all.filter((r) => r.status !== 'pending')
  const told = (message: string | null, failed: string | null = null) => {
    setNotice(message)
    setError(failed)
    reload.current()
  }

  // Requests come while the page is open: ask again every 15 seconds, and whenever something changed. A new count tells the navigation's badge, so the two agree.
  useRefresh(() => reload.current(), 15_000)
  useEffect(() => {
    reload.current = () => {
      requests.reload()
      hours.reload()
    }
  })
  useEffect(() => {
    const again = () => {
      if (document.visibilityState === 'visible') reload.current()
    }
    window.addEventListener(CHANGED, again)
    return () => window.removeEventListener(CHANGED, again)
  }, [])
  const waiting = requests.data ? pending.length : null
  const counted = useRef<number | null>(null)
  useEffect(() => {
    if (waiting === null) return
    if (counted.current !== null && counted.current !== waiting) window.dispatchEvent(new Event(CHANGED))
    counted.current = waiting
  }, [waiting])

  return (
    <>
      <PageHeader
        title="Approvals"
        docs={GUIDE.approvals}
      />
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {requests.error && <ErrorBox error={requests.error} onRetry={requests.reload} />}
      {!requests.data && !requests.error && <Loading />}
      {hours.error && <ErrorBox error={hours.error} onRetry={hours.reload} />}
      {hours.data && hours.data.length > 0 && (
        <ul className="hours" aria-label="Clients that read without asking">
          {hours.data.map((h) => (
            <Hour key={h.client} h={h} waiting={all.filter((r) => r.covered && r.client === h.client).length} onEnded={told} />
          ))}
        </ul>
      )}
      {requests.data && pending.length === 0 && <Empty icon="approvals">Nothing waits for you.</Empty>}
      {cards(desk, all).map((card) =>
        card.ticks ? (
          <ClientRequests
            key={card.key}
            asked={card.requests}
            all={all}
            fresh={desk.fresh}
            left={desk.left}
            onLeft={(left) => setDesk((before) => tick(before, left))}
            onDecided={told}
          />
        ) : (
          card.requests.map((r) => <Request key={r.id} r={r} onDecided={told} />)
        ),
      )}
      {decided.length > 0 && (
        <section className="panel">
          <h2>Decided in the last hour</h2>
          <table className="list phone-cards">
            <tbody>
              {decided.map((r) => (
                <tr key={r.id}>
                  <td>{r.clientName}</td>
                  <td>
                    {r.kind === 'reveal' && 'Values in clear from '}
                    <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
                  </td>
                  <td>
                    {r.status}
                    {r.scope ? ` (${r.scope})` : ''}
                  </td>
                  <td className="muted" title={r.decided ?? ''}>
                    {relative(r.decided)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      )}
    </>
  )
}

/** An hour that runs: which client reads without asking and until when, and ending it. */
function Hour({ h, waiting, onEnded }: { h: HourView; waiting: number; onEnded: (message: string | null, failed?: string | null) => void }) {
  const [busy, setBusy] = useState(false)

  async function end() {
    setBusy(true)
    try {
      const done = await api.post<{ message?: string }>(`/api/approvals/hours/${h.client}/end`, {})
      onEnded(done.message ?? 'Ended.')
    } catch (e) {
      onEnded(null, message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <li className="row">
      <div>
        <strong>{h.clientName}</strong> reads without asking until {new Date(h.until).toLocaleTimeString(undefined, { timeStyle: 'short' })}
        {waiting > 0 && <p className="muted small">{count(waiting, 'document')} it asked for before pass on its next try.</p>}
      </div>
      <button type="button" className="ghost" disabled={busy} aria-label={`End ${h.clientName}'s hour now`} onClick={() => void end()}>
        End now
      </button>
    </li>
  )
}

/** Several requests of one client: an answer for those that are ticked, or an hour for all it asks. */
function ClientRequests({
  asked,
  all,
  fresh,
  left,
  onLeft,
  onDecided,
}: {
  asked: ApprovalView[]
  /** Everything the page knows of, decided requests too. */
  all: ApprovalView[]
  fresh: ReadonlySet<string>
  left: ReadonlySet<string>
  onLeft: (left: ReadonlySet<string>) => void
  onDecided: (message: string | null, failed?: string | null) => void
}) {
  const [sent, setSent] = useState<ReadonlySet<string>>(new Set())
  const [busy, setBusy] = useState(false)
  const name = asked[0].clientName

  async function hour() {
    setBusy(true)
    try {
      const done = await api.post<{ message?: string }>(`/api/approvals/${hourWith(asked, all).id}`, { action: 'hour' })
      onDecided(done.message ?? 'Decided.')
    } catch (e) {
      onDecided(null, message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <article className="surface request">
      <ApprovalDocs
        title={`${name} asks for ${count(asked.length, 'document')}`}
        docs={asked.map((r) => ({ request: r, name: r.docTitle ?? r.doc, fresh: fresh.has(r.id) }))}
        reader="it"
        expires
        left={left}
        onLeft={onLeft}
        sent={sent}
        onSent={setSent}
        answer={(id, action) => api.post(`/api/approvals/${id}`, { action })}
        onAnswered={(answered) => {
          const { action, done } = answered
          const what = count(done, 'document')
          const said =
            action === 'deny'
              ? `Denied ${what}. ${name} is told no and gets nothing of ${done === 1 ? 'it' : 'them'}.`
              : `Approved ${what}. ${name} gets ${done === 1 ? 'it' : 'each'} on its next try, once.`
          onDecided(done > 0 ? said : null, notAnswered(answered))
        }}
      />
      <div className="ask-hour">
        <p className="muted small">
          Or let it read without asking for an hour, ticked or not. Documents in quarantine still ask, and what you denied stays denied.
        </p>
        <button type="button" disabled={busy || asked.some((r) => sent.has(r.id))} onClick={() => void hour()}>
          Approve this client for an hour
        </button>
      </div>
    </article>
  )
}

function Request({ r, onDecided }: { r: ApprovalView; onDecided: (message: string) => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function decide(action: 'once' | 'hour' | 'deny') {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<{ message?: string }>(`/api/approvals/${r.id}`, { action })
      onDecided(done.message ?? 'Decided.')
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (r.kind === 'reveal') return <Reveal r={r} busy={busy} error={error} onClearError={() => setError(null)} decide={decide} />

  return (
    <article className="surface request">
      <header className="request-head">
        <h2>
          {r.clientName} asks for <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
        </h2>
        <span className="request-when">
          <TierBadge tier={r.tier} /> · expires {relative(r.expires)}
        </span>
      </header>
      <p className="muted small">
        {relative(r.created)} · {r.pages ? `pages ${r.pages} · ` : ''}waits because: {r.reasons.join('; ')}
      </p>
      <Payload text={r.payload ?? '(no text)'} label={`Exactly what it would get${r.redacted ? ', redacted' : ''}`} />
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {/* On a phone the three stand as full-width rows, the approval on top (styles/phone.css). */}
      <div className="request-actions">
        <ActionBar
          start={
            <button type="button" disabled={busy} onClick={() => void decide('deny')}>
              Deny
            </button>
          }
        >
          {!r.flagged && r.hourAllowed !== false && (
            <button type="button" disabled={busy} onClick={() => void decide('hour')}>
              Approve this client for an hour
            </button>
          )}
          <button type="button" className="primary" disabled={busy} onClick={() => void decide('once')}>
            Approve this request
          </button>
        </ActionBar>
      </div>
    </article>
  )
}

/**
 * A request to see redacted values in clear: which values, labelled as clear text to the
 * client, approved once only; there is no hour for these.
 */
function Reveal({
  r,
  busy,
  error,
  onClearError,
  decide,
}: {
  r: ApprovalView
  busy: boolean
  error: string | null
  onClearError: () => void
  decide: (action: 'once' | 'deny') => Promise<void>
}) {
  const to = r.trust === 'local' ? 'a local client' : 'a cloud client'
  return (
    <article className="surface request reveal">
      <header className="request-head">
        <h2>
          {r.clientName} asks to see values in clear from <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
        </h2>
        <span className="request-when">
          <TierBadge tier={r.tier} /> · expires {relative(r.expires)}
        </span>
      </header>
      <p className="muted small">
        {relative(r.created)} · {(r.placeholders ?? []).join(', ')}
      </p>
      <Notice kind="warn">
        <strong>{to} would get these values unredacted.</strong> This is only for one answer.
      </Notice>
      <pre className="extracted">{r.payload ?? '(no values)'}</pre>
      {error && <ErrorBox error={error} onClose={onClearError} />}
      <ActionBar
        start={
          <button type="button" disabled={busy} onClick={() => void decide('deny')}>
            Deny
          </button>
        }
      >
        <button type="button" className="primary" disabled={busy} onClick={() => void decide('once')}>
          Show these values, once
        </button>
      </ActionBar>
    </article>
  )
}
