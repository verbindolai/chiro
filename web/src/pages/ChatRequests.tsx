import { useEffect, useState } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { ApprovalDocs, Payload } from '../approval-docs.tsx'
import { notAnswered } from '../approvals.ts'
import { together } from '../chat.ts'
import { count } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import type { ApprovalView, ChatItemView } from '../types.ts'
import { ActionBar, ErrorBox, Loading, Notice, TierBadge } from '../ui.tsx'
import { DocName } from './ChatParts.tsx'

/** What this chat's turn waits for: the documents you decide on together in one card, and a card for each other request. */
export function WaitingRequests({ items, conversation }: { items: ChatItemView[]; conversation: string }) {
  const ids = items.map((i) => i.approval).join(' ')
  const requests = useLoad(() => api.get<ApprovalView[]>('/api/approvals'), [ids])
  const [sent, setSent] = useState<ReadonlySet<string>>(new Set())
  // What a request is, its list says: until then it has no card, which would change under your finger.
  const known = items.filter((i) => !requests.loading || requests.data?.some((r) => r.id === i.approval))
  if (known.length === 0) return <Loading />
  const { group, alone } = together(known, requests.data, sent)
  return (
    <>
      {group.length > 0 && <ApprovalGroup asked={group} conversation={conversation} sent={sent} setSent={setSent} />}
      {alone.map((item) => (
        <ApprovalCard key={item.approval} item={item} conversation={conversation} />
      ))}
    </>
  )
}

/** Several documents the model asked for in one step, all ticked at first. What is not ticked goes on waiting here. */
function ApprovalGroup({
  asked,
  conversation,
  sent,
  setSent,
}: {
  asked: ReturnType<typeof together>['group']
  conversation: string
  /** The requests you answered here, until the turn takes them off the card. */
  sent: ReadonlySet<string>
  setSent: (sent: ReadonlySet<string>) => void
}) {
  const [left, setLeft] = useState<ReadonlySet<string>>(new Set())
  const [error, setError] = useState<string | null>(null)

  const key = asked.map((a) => a.request.id).join(' ')
  // Requests came, or were decided, while the page was open: the count on Approvals should know.
  useEffect(() => {
    window.dispatchEvent(new Event(CHANGED))
  }, [key])

  return (
    <article className="surface chat-ask">
      <p className="chat-ask-label">
        <Icon name="approvals" size={15} /> Needs your approval
      </p>
      <ApprovalDocs
        title={count(asked.length, 'document')}
        docs={asked.map(({ item, request }) => ({ request, name: item.docTitle ?? 'a document no longer in the vault' }))}
        reader="the model"
        left={left}
        onLeft={setLeft}
        sent={sent}
        onSent={(next) => {
          setSent(next)
          setError(null)
        }}
        answer={(id, action) =>
          action === 'skip'
            ? api.post(`/api/chat/conversations/${conversation}/skip`, { approval: id })
            : api.post(`/api/approvals/${id}`, { action })
        }
        onAnswered={(answered) => setError(notAnswered(answered))}
        skip="The chat answers without the ticked documents. Their requests stay under Approvals."
        error={error && <ErrorBox error={error} onClose={() => setError(null)} />}
      />
    </article>
  )
}

/**
 * A request of this chat that waits for you, where the model asked: which document, exactly what
 * would be sent, and your answer. Deny stands at the left; Approve, the way on, at the right. The
 * turn waits meanwhile. The same request is on Approvals, and an answer there counts here too.
 */
function ApprovalCard({ item, conversation }: { item: ChatItemView; conversation: string }) {
  const id = item.approval ?? ''
  const requests = useLoad(() => api.get<ApprovalView[]>('/api/approvals'), [id])
  const request = requests.data?.find((r) => r.id === id) ?? null
  const [sent, setSent] = useState<'once' | 'deny' | 'skip' | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [open, setOpen] = useState(false)
  const clear = item.tool === 'reveal'

  // A request came while the page was open: the count on Approvals should know.
  useEffect(() => {
    window.dispatchEvent(new Event(CHANGED))
  }, [id])

  // The card stays until the turn says what became of the call; a second answer is not taken meanwhile.
  async function answer(action: 'once' | 'deny' | 'skip') {
    setSent(action)
    setError(null)
    try {
      if (action === 'skip') await api.post(`/api/chat/conversations/${conversation}/skip`, { approval: id })
      else await api.post(`/api/approvals/${id}`, { action })
    } catch (e) {
      setError(message(e))
      setSent(null)
    }
  }

  const busy = sent !== null
  const to = request?.trust === 'local' ? 'a local model' : 'a cloud model'
  return (
    <article className={`surface chat-ask${clear ? ' reveal' : ''}`}>
      <p className="chat-ask-label">
        <Icon name="approvals" size={15} /> Needs your approval
      </p>
      <h2>
        {clear ? 'Values in clear from ' : ''}
        <DocName item={item} />
      </h2>
      {request && (
        <p className="ask-facts muted">
          <TierBadge tier={request.tier} />
          {request.pages ? ` · pages ${request.pages}` : ''}
          {clear ? ` · ${(request.placeholders ?? []).join(', ')}` : request.redacted ? ' · sent redacted' : ' · sent in clear'}
          {!clear && request.reasons.length > 0 ? ` · waits because: ${request.reasons.join('; ')}` : ''}
        </p>
      )}
      {requests.error && <ErrorBox error={requests.error} onRetry={requests.reload} />}
      {request && clear && (
        <>
          <Notice kind="warn">
            <strong>{to} would get these values unredacted.</strong> This is only for one answer.
          </Notice>
          <pre className="extracted">{request.payload ?? '(no values)'}</pre>
        </>
      )}
      {request && !clear && (
        <>
          <button type="button" className="link small-link handle" aria-expanded={open} onClick={() => setOpen(!open)}>
            {open ? 'Hide what would be sent' : 'Show what would be sent'}
          </button>
          {open && (
            <Payload
              text={request.payload ?? '(no text)'}
              label={`Exactly what the model would get${request.redacted ? ', redacted' : ''}`}
            />
          )}
        </>
      )}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      <div className="request-actions">
        <ActionBar
          start={
            <button type="button" disabled={busy} onClick={() => void answer('deny')}>
              Deny
            </button>
          }
        >
          <button
            type="button"
            className="ghost"
            disabled={busy}
            title="The chat answers without this document. The request stays under Approvals."
            onClick={() => void answer('skip')}
          >
            Not now
          </button>
          <button type="button" className="primary" disabled={busy} onClick={() => void answer('once')}>
            {clear ? 'Show these values, once' : 'Approve'}
          </button>
        </ActionBar>
      </div>
    </article>
  )
}
