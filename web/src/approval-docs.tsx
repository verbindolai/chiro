import { useState, type ReactNode } from 'react'
import { message } from './api.ts'
import type { Answer, Answered } from './approvals.ts'
import { count, relative } from './format.ts'
import type { ApprovalView } from './types.ts'
import { ActionBar, Link, TierBadge } from './ui.tsx'

/** One document of several you decide on together. */
export type AskedDoc = { request: ApprovalView; name: string; /** It came while you looked at the others. */ fresh?: boolean }

/**
 * Several documents that wait for you, in one card on Approvals and in the chat: one answer for those that
 * are ticked, the others go on waiting. Each is a request of its own: [answer] is asked for each by itself,
 * and each leaves the card once the caller no longer lists it.
 */
export function ApprovalDocs({
  title,
  docs,
  reader,
  expires,
  left,
  onLeft,
  sent,
  onSent,
  answer,
  onAnswered,
  skip,
  error,
}: {
  title: ReactNode
  docs: AskedDoc[]
  /** Who would get the text, for its caption: "the model". */
  reader: string
  /** Say of each document when its request expires. */
  expires?: boolean
  /** The requests that are not ticked. */
  left: ReadonlySet<string>
  onLeft: (left: ReadonlySet<string>) => void
  /** The requests you answered here, until the caller takes them off the card. */
  sent: ReadonlySet<string>
  onSent: (sent: ReadonlySet<string>) => void
  answer: (id: string, action: Answer) => Promise<unknown>
  onAnswered: (answered: Answered) => void
  /** Offers "Not now", with what it does as its tooltip. */
  skip?: string
  error?: ReactNode
}) {
  const [open, setOpen] = useState<string | null>(null)
  const ids = docs.map((d) => d.request.id)
  const ticked = ids.filter((id) => !sent.has(id) && !left.has(id))
  const busy = ids.some((id) => sent.has(id))

  const mark = (on: boolean, which: string[]) => {
    const next = new Set(left)
    for (const id of which) {
      if (on) next.delete(id)
      else next.add(id)
    }
    onLeft(next)
  }

  async function decide(action: Answer) {
    const chosen = ticked
    onSent(new Set(chosen))
    const failed: string[] = []
    let why = ''
    for (const id of chosen) {
      try {
        await answer(id, action)
      } catch (e) {
        failed.push(id)
        why = message(e)
      }
    }
    if (failed.length > 0) onSent(new Set(chosen.filter((id) => !failed.includes(id))))
    onAnswered({ action, done: chosen.length - failed.length, failed: failed.length, why })
  }

  const n = count(ticked.length, 'document')
  const none = busy || ticked.length === 0
  return (
    <>
      <div className="ask-head">
        <h2>{title}</h2>
        <span className="small">
          <button type="button" className="link" disabled={busy} onClick={() => mark(true, ids)}>
            All
          </button>{' '}
          ·{' '}
          <button type="button" className="link" disabled={busy} onClick={() => mark(false, ids)}>
            None
          </button>
        </span>
      </div>
      <ul className="ask-docs" aria-label="Documents that need your approval">
        {docs.map(({ request, name, fresh }) => {
          const { id } = request
          const why = request.reasons.filter((reason) => reason !== `tier ${request.tier}`)
          return (
            <li key={id}>
              <label>
                <input
                  type="checkbox"
                  checked={sent.has(id) || !left.has(id)}
                  disabled={busy}
                  onChange={() => mark(left.has(id), [id])}
                />
                <span>
                  {name}
                  {fresh && <strong className="ask-fresh"> New</strong>}
                </span>
              </label>
              <p className="ask-facts muted">
                <TierBadge tier={request.tier} />
                {request.pages ? ` · pages ${request.pages}` : ''}
                {request.redacted ? ' · sent redacted' : ' · sent in clear'}
                {why.length > 0 ? ` · waits because: ${why.join('; ')}` : ''}
                {expires ? ` · expires ${relative(request.expires)}` : ''}
                {' · '}
                <button
                  type="button"
                  className="link"
                  aria-expanded={open === id}
                  aria-label={`${open === id ? 'Hide' : 'Show'} what would be sent of ${name}`}
                  onClick={() => setOpen(open === id ? null : id)}
                >
                  {open === id ? 'Hide text' : 'Show text'}
                </button>
                {' · '}
                <Link to={`/documents/${request.doc}`} aria-label={`Open ${name}`}>
                  Open
                </Link>
              </p>
              {open === id && (
                <Payload
                  text={request.payload ?? '(no text)'}
                  label={`Exactly what ${reader} would get${request.redacted ? ', redacted' : ''}`}
                />
              )}
            </li>
          )
        })}
      </ul>
      {error}
      <div className="request-actions">
        <ActionBar
          start={
            <button type="button" disabled={none} onClick={() => void decide('deny')}>
              Deny {n}
            </button>
          }
        >
          {skip && (
            <button type="button" className="ghost" disabled={none} title={skip} onClick={() => void decide('skip')}>
              Not now
            </button>
          )}
          <button type="button" className="primary" disabled={none} onClick={() => void decide('once')}>
            Approve {n}
          </button>
        </ActionBar>
      </div>
    </>
  )
}

/** What a client would get: the first lines, the rest one press away. */
export function Payload({ text, label }: { text: string; label: string }) {
  const [all, setAll] = useState(false)
  const lines = text.split('\n')
  const long = lines.length > 8
  return (
    <figure className="payload">
      <figcaption className="muted small">{label}:</figcaption>
      <pre className="extracted">{all || !long ? text : lines.slice(0, 8).join('\n')}</pre>
      {long && (
        <button type="button" className="link small-link handle" onClick={() => setAll(!all)} aria-expanded={all}>
          {all ? 'Show less' : `Show all ${lines.length} lines`}
        </button>
      )}
    </figure>
  )
}
