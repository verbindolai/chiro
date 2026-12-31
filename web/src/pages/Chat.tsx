import { useEffect, useRef, useState } from 'react'
import { api } from '../api.ts'
import { keepChoices, keptFor, shortens, tokenCount } from '../chat.ts'
import { change } from '../chatactions.ts'
import { dropFromPanel } from '../chatpanel.ts'
import { GUIDE } from '../docs.ts'
import { count, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { navigate } from '../router.ts'
import type { ChatView, ConversationRef } from '../types.ts'
import { ActionBar, ConfirmButton, ConfirmDialog, Empty, ErrorBox, Link, Loading, Notice, PageHeader } from '../ui.tsx'
import { estimate } from '../usage.ts'
import { WhereToFix } from './ChatParts.tsx'

/** The conversations with the models you set up as chats, and how long they are kept. */
export default function Chats() {
  const chat = useLoad(() => api.get<ChatView>('/api/chat'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [removing, setRemoving] = useState<ConversationRef | null>(null)
  const data = chat.data
  const chats = data?.chats ?? []
  const conversations = data?.conversations ?? []

  // A conversation that answers says so in the list: ask again while one does.
  const answering = conversations.some((c) => c.running)
  const reload = useRef(chat.reload)
  useEffect(() => {
    reload.current = chat.reload
  })
  useEffect(() => {
    if (!answering) return
    const timer = window.setInterval(() => reload.current(), 4000)
    return () => window.clearInterval(timer)
  }, [answering])

  function changed(text: string) {
    setNotice(text)
    chat.reload()
  }

  return (
    <>
      <PageHeader
        title="Conversations"
        docs={GUIDE.chat}
      >
        {chats.length > 0 && (
          <button type="button" className="primary" onClick={() => navigate('/chat')}>
            <Icon name="plus" size={16} />
            New chat
          </button>
        )}
      </PageHeader>
      {notice && <Notice kind="ok" onClose={() => setNotice(null)}>{notice}</Notice>}
      {chat.error && <ErrorBox error={chat.error} onRetry={chat.reload} />}
      {!data && !chat.error && <Loading />}
      {data && chats.length === 0 && (
        <Empty
          icon="chat"
          action={
            <button type="button" className="primary" onClick={() => navigate('/clients?add=chat')}>
              Add a chat
            </button>
          }
        >
          No chat is set up yet.
        </Empty>
      )}
      {chats
        .filter((c) => c.problem)
        .map((c) => (
          <Notice kind="warn" key={c.id}>
            <span>
              <strong>{c.name} cannot answer now.</strong> {c.problem} <WhereToFix />
            </span>
          </Notice>
        ))}
      {data && chats.length > 0 && conversations.length === 0 && <Empty icon="chat">No conversations yet.</Empty>}
      {conversations.length > 0 && (
        <ul className="chat-list">
          {conversations.map((c) => (
            <li key={c.id} className="chat-row">
              <Link to={`/chat/${c.id}`} className="chat-row-main">
                <span className="chat-row-title">{c.title || 'New conversation'}</span>
                <span className="chat-row-meta">
                  {c.running && <span className="chat-answering">Answering… · </span>}
                  {c.clientName} · {relative(c.updated)}
                  {(c.inputTokens ?? 0) + (c.outputTokens ?? 0) > 0 && (
                    <>
                      {' '}
                      · {tokenCount(c.inputTokens ?? 0)} in, {tokenCount(c.outputTokens ?? 0)} out
                      {typeof c.cost === 'number' && <> · {estimate(c.cost)}</>}
                    </>
                  )}
                </span>
              </Link>
              <button
                type="button"
                className="ghost icon-only"
                aria-label={`Remove the conversation “${c.title || 'New conversation'}”`}
                title="Remove"
                onClick={() => setRemoving(c)}
              >
                <Icon name="trash" />
              </button>
            </li>
          ))}
        </ul>
      )}
      {data && (chats.length > 0 || conversations.length > 0) && <Keeping key={data.retentionDays} view={data} onChanged={changed} />}
      {removing && (
        <ConfirmDialog
          title="Remove this conversation?"
          confirm="Remove"
          danger
          onConfirm={() =>
            change(`/api/chat/conversations/${removing.id}/remove`, {}, (said) => {
              dropFromPanel(removing.id)
              changed(said)
            })
          }
          onClose={() => setRemoving(null)}
        >
          <p>
            “{removing.title || 'New conversation'}” is deleted from this server. This can’t be undone.
          </p>
        </ConfirmDialog>
      )}
    </>
  )
}

/** What a conversation holds, how long conversations are kept, and the way to remove them all. */
function Keeping({ view, onChanged }: { view: ChatView; onChanged: (message: string) => void }) {
  const [days, setDays] = useState(view.retentionDays)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const time = (d: number) => (d === 0 ? 'Until I remove them' : count(d, 'day'))
  const save = () => change('/api/chat/retention', { days }, onChanged)
  return (
    <section className="panel chat-keeping" aria-labelledby="chat-keeping-title">
      <h2 id="chat-keeping-title">Stored conversations</h2>
      {!view.editable && <p className="muted">Kept {keptFor(view.retentionDays)}.</p>}
      {view.editable && (
        <div className="chat-keep">
          <label>
            Keep conversations
            <select value={days} onChange={(e) => setDays(Number(e.target.value))}>
              {keepChoices(view.retentionDays).map((d) => (
                <option key={d} value={d}>
                  {time(d)}
                </option>
              ))}
            </select>
          </label>
          {days !== view.retentionDays &&
            (shortens(view.retentionDays, days) ? (
              // A shorter time removes at once what is older: that asks first.
              <ConfirmButton label="Save" title={`Keep conversations for ${count(days, 'day')} only?`} confirm="Save and remove older ones" onConfirm={save}>
                <p>
                  Conversations that were not used for more than {count(days, 'day')} are deleted now. This can’t be undone.
                </p>
              </ConfirmButton>
            ) : (
              <button
                type="button"
                disabled={busy}
                onClick={() =>
                  void run(async () => {
                    setError(await save())
                  })
                }
              >
                Save
              </button>
            ))}
        </div>
      )}
      {error && <ErrorBox error={error} onClose={() => setError(null)} />}
      {view.conversations.length > 0 && (
        <ActionBar
          start={
            <ConfirmButton
              label="Remove all conversations"
              title={`Remove ${view.conversations.length === 1 ? 'the conversation' : `all ${view.conversations.length} conversations`}?`}
              confirm="Remove all"
              onConfirm={() =>
                change('/api/chat/conversations/remove-all', {}, (said) => {
                  dropFromPanel(null)
                  onChanged(said)
                })
              }
            >
              <p>
                They are deleted from this server. This can’t be undone.
              </p>
            </ConfirmButton>
          }
        />
      )}
    </section>
  )
}
