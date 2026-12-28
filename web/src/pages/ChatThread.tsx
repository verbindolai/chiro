import { useCallback, useEffect, useLayoutEffect, useReducer, useRef, useState, useSyncExternalStore, type ReactNode, type RefObject } from 'react'
import { api, ApiError, message } from '../api.ts'
import { handed, remember, remembered, watch } from '../ask.ts'
import { opened, references, shown, streaming, thread, tokenCount } from '../chat.ts'
import { change } from '../chatactions.ts'
import { useFollowEnd, useRunningTurn } from '../chathooks.ts'
import { closePanel, dropFromPanel, holdInPanel, keepDraft, lastPage, openPanel, ROOM } from '../chatpanel.ts'
import { count, relative } from '../format.ts'
import { useLoad, useMedia } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { navigate } from '../router.ts'
import type { AttachedView, ChatItemView, ChatView, ConversationView } from '../types.ts'
import { ActionBar, ConfirmDialog, Empty, ErrorBox, Link, Loading, Menu, Notice, PageHeader } from '../ui.tsx'
import { estimate } from '../usage.ts'
import { Composer } from './ChatComposer.tsx'
import { WhereToFix } from './ChatParts.tsx'
import { Items } from './ChatTurns.tsx'

/** How many conversations a new chat lists under its field. */
const RECENT = 4

/**
 * One conversation: what was asked and answered, the answer that comes in, and the field for the
 * next question. Without an [id] it is a new one, made with its first question. In the [panel]
 * beside another page it is the same conversation, with the panel's own way to move about.
 */
export function ChatThread({ id, panel = false }: { id: string | null; panel?: boolean }) {
  const [state, dispatch] = useReducer(thread, id, opened)
  // The address names the conversation. One made here is already the one it names; any other starts the page afresh.
  useLayoutEffect(() => {
    dispatch({ type: 'open', id })
  }, [id])
  const room = useMedia(ROOM)
  // An open panel holds what the page shows, so it goes on beside the next page.
  const held = state.id
  useEffect(() => {
    if (!panel && held === id) holdInPanel(id)
  }, [panel, held, id])
  // What scrolls: the window, or the panel's own box.
  const scroll = useRef<HTMLDivElement>(null)
  /** Shows the conversation [to], or a new one, where this one stands. */
  const show = (to: string | null, replace = false) => {
    // One made just now does not bring back a panel that was closed meanwhile.
    if (panel && replace) holdInPanel(to)
    else if (panel) openPanel(to)
    else navigate(to ? `/chat/${to}` : '/chat', { replace })
  }

  // The chats of this chiro: a new conversation picks one, and every page says how long it is kept.
  const overview = useLoad(() => api.get<ChatView>('/api/chat'), [])
  const chats = overview.data?.chats
  const [picked, setPicked] = useState<string | null>(null)
  const [removing, setRemoving] = useState(false)
  // What comes with the page, for a new conversation only: a question from the search palette, or
  // a document or a folder from its own page.
  const handedOver = useSyncExternalStore(watch, handed)
  // Beside a page, the conversation that is open takes a document or a folder too.
  const asked = id === null || (panel && !handedOver?.text) ? handedOver : null

  const load = useCallback((conversation: string) => {
    api.get<ConversationView>(`/api/chat/conversations/${conversation}`).then(
      (loaded) => dispatch({ type: 'loaded', conversation: loaded }),
      (e: unknown) => dispatch({ type: 'failed', id: conversation, error: message(e), gone: e instanceof ApiError && e.status === 404 }),
    )
  }, [])

  // A conversation that is named and not read yet is asked for; one that could not be read, again on Try again.
  const shownId = state.id
  const wanted = shownId !== null && state.conversation === null && state.error === null
  useEffect(() => {
    if (shownId !== null && wanted) load(shownId)
  }, [shownId, wanted, load])

  // The running turn, read as it comes in.
  const flying = streaming(state)
  useRunningTurn({ id: shownId, flying, seen: state.live?.seen ?? 0, dispatch, load })

  const items = shown(state)
  const text = state.live?.text ?? ''
  const { follow, setContent } = useFollowEnd(scroll, { length: items.length, text, loaded: state.conversation !== null, flying })

  const conversation = state.conversation
  // One that takes no more questions has no field for what was handed over: a new one takes it.
  const refuses = panel && asked !== null && !!conversation?.closed
  useEffect(() => {
    if (refuses) openPanel(null)
  }, [refuses])

  const title = conversation?.title || firstWords(items) || 'New chat'
  const framed = (body: ReactNode) =>
    panel ? (
      <PanelFrame id={shownId} title={title} scroll={scroll}>
        {body}
      </PanelFrame>
    ) : (
      body
    )
  if (!conversation && state.error) {
    return framed(
      <>
        {!panel && <Crumbs />}
        <ErrorBox error={state.error} onRetry={shownId ? () => dispatch({ type: 'retry' }) : undefined} />
      </>,
    )
  }
  if (shownId !== null && !conversation) return framed(<Loading />)
  if (shownId === null && !chats) {
    return framed(overview.error ? <ErrorBox error={overview.error} onRetry={overview.reload} /> : <Loading />)
  }

  // A new conversation is with the chat picked here: the one a handed question names, the one
  // this browser used last, else the first that can answer.
  const offered = chats ?? []
  const fresh =
    offered.find((c) => c.id === asked?.chat) ??
    offered.find((c) => c.id === picked) ??
    offered.find((c) => c.id === remembered() && !c.problem) ??
    offered.find((c) => !c.problem) ??
    offered[0] ??
    null
  const chat = conversation ? (conversation.chat ?? null) : fresh

  if (!conversation && !fresh) {
    return framed(
      <>
        {!panel && (
          <>
            <Crumbs />
            <PageHeader title="New chat" />
          </>
        )}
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
      </>,
    )
  }

  /**
   * Sends [question] with what is [attached], making the conversation first when it is new. Null
   * when it is on its way, else what went wrong.
   */
  async function send(question: string, attached: AttachedView[]): Promise<string | null> {
    try {
      let to = shownId
      if (to === null) {
        if (!fresh) return 'Pick a chat first.'
        const made = await api.post<ConversationView>('/api/chat/conversations', { client: fresh.id })
        remember(fresh.id)
        dispatch({ type: 'made', conversation: made })
        keepDraft(null, { text: '', attached: [] })
        show(made.id, true)
        to = made.id
      }
      await api.post(`/api/chat/conversations/${to}/messages`, { text: question, attached: references(attached) })
      follow()
      dispatch({ type: 'sent', id: to, text: question, attached })
      return null
    } catch (e) {
      return message(e)
    }
  }

  const busy = state.live !== null
  const closed = conversation ? (conversation.closed ?? null) : (fresh?.problem ?? null)
  // A new conversation on its own page: the question in the middle, the last conversations under it.
  const start = !conversation && !panel && items.length === 0 && !busy
  const recent = start ? (overview.data?.conversations ?? []).slice(0, RECENT) : []
  const beside = room && (
    <button
      type="button"
      className="ghost icon-only"
      aria-label="Open beside"
      title="Keep this chat beside the other pages"
      onClick={() => {
        openPanel(shownId)
        navigate(lastPage())
      }}
    >
      <Icon name="panel" />
    </button>
  )
  return framed(
    <div className={start ? 'chat-thread start' : 'chat-thread'} ref={setContent}>
      {!panel && !start && (
        <header className="chat-head">
          <Link to="/chat/all" className="chat-head-back" aria-label="All conversations" title="All conversations">
            <Icon name="chevronLeft" />
          </Link>
          <h1 title={title}>{title}</h1>
          <button type="button" className="ghost icon-only" aria-label="New chat" title="New chat" onClick={() => navigate('/chat')}>
            <Icon name="plus" />
          </button>
          {beside}
          {conversation && (
            <Menu title="More for this conversation" className="ghost icon-only" label={<Icon name="more" size={20} />}>
              <button type="button" className="menu-item" onClick={() => setRemoving(true)}>
                Remove…
              </button>
            </Menu>
          )}
        </header>
      )}
      {removing && conversation && (
        <ConfirmDialog
          title="Remove this conversation?"
          confirm="Remove"
          danger
          onConfirm={() =>
            change(`/api/chat/conversations/${conversation.id}/remove`, {}, () => {
              dropFromPanel(conversation.id)
              navigate('/chat/all')
            })
          }
          onClose={() => setRemoving(false)}
        >
          <p>It is deleted from this server. This can’t be undone.</p>
        </ConfirmDialog>
      )}
      {start && <h1 className="chat-start-title">What are you looking for?</h1>}
      {!conversation && closed && (
        <Notice kind="warn">
          <span>
            <strong>{fresh?.name} cannot answer now.</strong> {closed} {fresh && <WhereToFix />}
          </span>
        </Notice>
      )}
      {!start && <Items items={items} streamed={text} running={flying} conversation={shownId} />}
      {state.error && conversation && <ErrorBox error={state.error} onRetry={() => load(conversation.id)} />}
      {conversation && conversation.calls > 0 && !busy && (
        <p className="chat-usage muted">
          {tokenCount(conversation.inputTokens)} tokens in, {tokenCount(conversation.outputTokens)} out, in{' '}
          {count(conversation.calls, 'model call')}
          {typeof conversation.cost === 'number' && (
            <span title="From the prices you entered for its provider. What the provider bills may differ.">
              {' '}
              · {estimate(conversation.cost)}
            </span>
          )}
        </p>
      )}
      {closed && conversation && (
        <Notice kind="warn">
          <span>{closed}</span>
          <ActionBar>
            {conversation.chat?.budget ? (
              // Next month, or with a higher budget, this conversation goes on: a new one would not help.
              <button type="button" onClick={() => navigate('/ai')}>
                AI providers
              </button>
            ) : (
              <button type="button" onClick={() => show(null)}>
                New chat
              </button>
            )}
          </ActionBar>
        </Notice>
      )}
      {!closed && (
        <Composer
          key={state.page}
          running={flying}
          busy={busy}
          id={shownId}
          panel={panel}
          // Without a head, the field is the only place a button belongs to.
          extra={start && beside}
          chat={chat}
          choices={conversation ? [] : offered}
          onPick={setPicked}
          asked={asked}
          onSend={send}
          onStop={() => (shownId ? change(`/api/chat/conversations/${shownId}/stop`, {}, () => undefined) : Promise.resolve(null))}
        />
      )}
      {recent.length > 0 && (
        <section className="chat-recent" aria-labelledby="chat-recent-title">
          <div className="section-head">
            <h2 id="chat-recent-title">Recent</h2>
            <Link to="/chat/all" className="small-link">
              All conversations
            </Link>
          </div>
          <ul>
            {recent.map((c) => (
              <li key={c.id}>
                <Link to={`/chat/${c.id}`}>
                  <span className="chat-row-title">{c.title || 'New conversation'}</span>
                  <span className={c.running ? 'chat-answering' : 'muted'}>{c.running ? 'Answering…' : relative(c.updated)}</span>
                </Link>
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>,
  )
}

/** The chat beside another page. */
export function ChatPanel({ id }: { id: string | null }) {
  return (
    <aside className="chat-panel" aria-label="Chat">
      <ChatThread id={id} panel />
    </aside>
  )
}

/** The panel's head, which stays, over the conversation, which scrolls in its own box. */
function PanelFrame({
  id,
  title,
  scroll,
  children,
}: {
  id: string | null
  title: string
  scroll: RefObject<HTMLDivElement | null>
  children: ReactNode
}) {
  return (
    <>
      <header className="chat-panel-head">
        <h2 title={title}>{title}</h2>
        {id !== null && (
          <button type="button" className="ghost icon-only" aria-label="New chat" title="New chat" onClick={() => openPanel(null)}>
            <Icon name="plus" />
          </button>
        )}
        <button
          type="button"
          className="ghost icon-only"
          aria-label="Full page"
          title="Full page"
          onClick={() => navigate(id ? `/chat/${id}` : '/chat')}
        >
          <Icon name="external" />
        </button>
        <button type="button" className="ghost icon-only" aria-label="Close the chat" title="Close" onClick={closePanel}>
          <Icon name="close" />
        </button>
      </header>
      <div className="chat-panel-scroll" ref={scroll}>
        {children}
      </div>
    </>
  )
}

/** The start of the first question, cut as the server cuts it: a conversation's title until the server gave it one. */
function firstWords(items: ChatItemView[]): string {
  const question = items.find((i) => i.kind === 'user')?.text?.trim().replace(/\s+/g, ' ') ?? ''
  return question.length > 80 ? `${question.slice(0, 79).trimEnd()}…` : question
}

function Crumbs() {
  return (
    <nav className="crumbs" aria-label="Where this is">
      <Link to="/chat/all">Conversations</Link>
      <Icon name="chevronRight" size={14} />
    </nav>
  )
}
