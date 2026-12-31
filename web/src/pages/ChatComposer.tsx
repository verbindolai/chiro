import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { api } from '../api.ts'
import { fresh as unsent, take, type Asked } from '../ask.ts'
import { MOST_ATTACHED, attach, references, same, seenAs } from '../chat.ts'
import { draftOf, keepDraft } from '../chatpanel.ts'
import { tierName } from '../format.ts'
import { useFlight, useLoad, useMedia } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { SearchPalette } from '../palette.tsx'
import type { AttachedView, ChatClientView } from '../types.ts'
import { ErrorBox } from '../ui.tsx'
import { Attached } from './ChatParts.tsx'

/**
 * The field for the next question. Send is the way forward and stands at the right; while an
 * answer comes in, Stop stands there instead. What is attached stands above it, each with what
 * the chat may have of it: attaching releases nothing, the model reads through the gate.
 */
export function Composer({
  choices,
  onPick,
  id,
  panel,
  extra,
  running,
  busy,
  chat,
  asked,
  onSend,
  onStop,
}: {
  /** The conversation the field belongs to; null for one that is not made yet. */
  id: string | null
  /** The field stands beside another page, which keeps the focus. */
  panel: boolean
  /** One more button beside "attach". */
  extra?: ReactNode
  /** An answer is coming in: it can be stopped. */
  running: boolean
  /** No question can be sent now: one is on its way or just ended. */
  busy: boolean
  /** The chat the question goes to. */
  chat: ChatClientView | null
  /** What came with the page: a question is sent as if it were written here, and what is attached waits here for one. */
  asked?: Asked | null
  onSend: (text: string, attached: AttachedView[]) => Promise<string | null>
  onStop: () => Promise<string | null>
  /** The chats a new conversation can be with; none once it has one. */
  choices: ChatClientView[]
  onPick: (id: string) => void
}) {
  // A question handed over whole is sent alone, without what an earlier visit left in the field.
  const [left] = useState(() => (asked?.text ? { text: '', attached: [] } : draftOf(id)))
  const [text, setText] = useState(left.text)
  const [attached, setAttached] = useState<AttachedView[]>(left.attached)
  useEffect(() => keepDraft(id, { text, attached }), [id, text, attached])
  const [picking, setPicking] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [sending, run] = useFlight()
  const field = useRef<HTMLTextAreaElement>(null)
  // On a phone the keyboard's Enter makes a new line; with a keyboard it sends, Shift+Enter makes the line.
  const touch = useMedia('(pointer: coarse)')

  // The field grows with what is written, up to a few lines.
  useLayoutEffect(() => {
    const el = field.current
    if (!el) return
    el.style.height = 'auto'
    el.style.height = `${Math.min(el.scrollHeight, 320)}px`
  }, [text])

  function submit(written = text, pointing = attached) {
    const question = written.trim()
    if (!question || busy || sending) return
    setError(null)
    void run(async () => {
      const problem = await onSend(question, pointing)
      if (problem) {
        // What was not sent stands in the field, with the reason above it.
        setError(problem)
        setText(written)
      } else {
        setText('')
        setAttached([])
      }
    })
  }

  // What came with the page is attached here; nothing is sent by that.
  const [came, setCame] = useState<Asked | null>(null)
  if (asked && asked !== came) {
    setCame(asked)
    if (asked.attached.length > 0) setAttached(asked.attached.reduce(attach, attached))
  }

  // What the chat may have of each, asked before anything is sent.
  const pointing = attached.map((a) => `${a.kind}:${a.target}`).join('\n')
  const seen = useLoad(
    () =>
      chat && attached.length > 0
        ? api
            .post<AttachedView[]>('/api/chat/attached', { client: chat.id, attached: references(attached) })
            .then((list) => ({ chat: chat.id, list }))
        : Promise.resolve(null),
    [chat?.id, pointing],
  )
  // An answer for another chat says nothing about this one: until this chat's comes, a chip says nothing.
  const answered = seen.data && seen.data.chat === chat?.id ? seen.data.list : []
  const chips = attached.map((a) => ({ ...a, ...answered.find((s) => same(s, a)) }))
  const unseen = chips.filter((c) => c.gone || c.access === 'hidden').length

  // After choosing something to attach, the question is written next.
  const chose = useRef(false)
  useEffect(() => {
    if (picking || !chose.current) return
    chose.current = false
    field.current?.focus()
  }, [picking])

  // A handed question is taken once and sent as one written here would be: should the chat refuse
  // it, it stands in the field with the reason. One that waited too long is only dropped.
  const send = useRef(submit)
  useEffect(() => {
    send.current = submit
  })
  const took = useRef<Asked | null>(null)
  useEffect(() => {
    if (!asked || took.current === asked) return
    took.current = asked
    take(asked)
    // With what is attached here by now: what came with the question, or what was already in the field.
    if (asked.text && unsent(asked)) send.current(asked.text)
    else if (panel) field.current?.focus()
  }, [asked, panel])

  return (
    <>
      <form
        className="chat-composer"
        onSubmit={(e) => {
          e.preventDefault()
          submit()
        }}
      >
        {error && <ErrorBox error={error} onClose={() => setError(null)} />}
        {chips.length > 0 && (
          <ul className="chat-chips" aria-label="Attached">
            {chips.map((one) => {
              const says = chat ? seenAs(one, chat.name) : null
              return (
                <li key={`${one.kind}:${one.target}`} className={`chat-chip${says?.bad ? ' bad' : ''}`}>
                  <Icon name={one.kind === 'folder' ? 'folder' : 'fileText'} size={15} />
                  <span className="chat-chip-name">
                    <Attached one={one} />
                  </span>
                  {says && (
                    <span className="flag" title={says.why}>
                      {says.words}
                    </span>
                  )}
                  <button
                    type="button"
                    className="chat-chip-remove"
                    aria-label={`Remove ${one.kind === 'folder' ? one.target : (one.title ?? 'the document')}`}
                    onClick={() => setAttached((list) => list.filter((a) => !same(a, one)))}
                  >
                    <Icon name="close" size={14} />
                  </button>
                </li>
              )
            })}
          </ul>
        )}
        {unseen > 0 && chat && (
          <p className="chat-composer-note warn">
            {chat.name} can’t see {unseen === chips.length ? (unseen === 1 ? 'this' : 'these') : `${unseen} of these`}.
          </p>
        )}
        <div className="chat-field">
          <textarea
            ref={field}
            value={text}
            rows={1}
            maxLength={20000}
            placeholder={id === null ? 'Ask about your archive' : 'Ask a follow-up'}
            aria-label="Your question"
            autoFocus={!touch && !panel}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey && !touch && !e.nativeEvent.isComposing) {
                e.preventDefault()
                submit()
              }
            }}
          />
          <div className="chat-field-foot">
            <button
              type="button"
              className="ghost icon-only"
              aria-label="Attach a document or a folder"
              title={attached.length >= MOST_ATTACHED ? `A question carries at most ${MOST_ATTACHED}.` : 'Attach a document or a folder'}
              aria-haspopup="dialog"
              disabled={attached.length >= MOST_ATTACHED}
              onClick={() => setPicking(true)}
            >
              <Icon name="plus" size={20} />
            </button>
            {extra}
            {chat && <Answerer chat={chat} choices={choices} onPick={onPick} />}
            {running ? (
              <button
                type="button"
                className="chat-send"
                aria-label="Stop"
                title="Stop"
                onClick={() =>
                  void run(async () => {
                    setError(await onStop())
                  })
                }
                disabled={sending}
              >
                <Icon name="stop" size={18} />
              </button>
            ) : (
              <button type="submit" className="primary chat-send" aria-label="Send" title="Send" disabled={busy || sending || !text.trim()}>
                <Icon name="send" size={18} />
              </button>
            )}
          </div>
        </div>
      </form>
      {picking && (
        // Beside the form, not in it: the palette covers the page, and its field is no part of the question.
        <SearchPalette
          pages={[]}
          pick={(one) => {
            chose.current = true
            setAttached((list) => attach(list, one))
          }}
          onClose={() => setPicking(false)}
        />
      )}
    </>
  )
}

/** Who answers, at the foot of the field: its name and what it sees; the model and where it runs in the title. */
function Answerer({ chat, choices, onPick }: { chat: ChatClientView; choices: ChatClientView[]; onPick: (id: string) => void }) {
  const where = `${chat.model}${chat.providerName ? ` at ${chat.providerName}` : ''}, ${chat.trust === 'local' ? 'local' : 'cloud'}. It sees documents up to ${tierName(chat.limit)}; Clients changes that.`
  return (
    <span className="chat-answerer" title={where}>
      <Icon name={chat.trust === 'local' ? 'computer' : 'cloud'} size={16} />
      {choices.length > 1 ? (
        <select aria-label="Chat with" value={chat.id} onChange={(e) => onPick(e.target.value)}>
          {choices.map((c) => (
            <option key={c.id} value={c.id}>
              {c.name}
            </option>
          ))}
        </select>
      ) : (
        <span className="chat-answerer-name">{chat.name}</span>
      )}
      <span className="muted">up to {tierName(chat.limit)}</span>
    </span>
  )
}
