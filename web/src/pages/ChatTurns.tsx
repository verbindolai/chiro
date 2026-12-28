import { useState, type ReactNode } from 'react'
import { api } from '../api.ts'
import { asks, planState, proposals, sources, turns, type Turn } from '../chat.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { Markdown } from '../markdown.tsx'
import { PlanCard } from '../planview.tsx'
import type { AppliedPlan, ChatItemView, PlanView } from '../types.ts'
import { Link } from '../ui.tsx'
import { vaultUrl } from '../vault.ts'
import { Attached } from './ChatParts.tsx'
import { WaitingRequests } from './ChatRequests.tsx'
import { ToolRow, type Plans } from './ChatTools.tsx'

/**
 * The conversation: each question, what the model did for it, its answer, and the documents the
 * answer rests on. What waits for you stands where the model asked: a request as a card with your
 * answer, a proposed plan as chiro renders it.
 */
export function Items({
  items,
  streamed,
  running,
  conversation,
}: {
  items: ChatItemView[]
  streamed: string
  running: boolean
  conversation: string | null
}) {
  const all = turns(items)
  // Which of the proposed plans still wait, and which you applied: asked once per proposal.
  const proposed = proposals(items)
  const asked = proposed.join(' ')
  const lists = useLoad(
    () =>
      asked
        ? Promise.all([api.get<PlanView[]>('/api/plans'), api.get<AppliedPlan[]>('/api/history?limit=200')])
        : Promise.resolve(null),
    [asked],
  )
  const [answered, setAnswered] = useState<Record<string, 'applied' | 'rejected'>>({})
  const [waitingPlans, appliedPlans] = lists.data ?? []
  const plans: Plans = {
    of: (id) => ({
      state: planState(id, waitingPlans, appliedPlans),
      plan: waitingPlans?.find((p) => p.id === id) ?? null,
      answered: answered[id] ?? null,
    }),
    answer: (id, outcome) => {
      setAnswered((before) => ({ ...before, [id]: outcome }))
      lists.reload()
    },
  }
  return (
    <ol className="chat-turns">
      {all.map((turn, i) => {
        const last = i === all.length - 1
        return (
          <TurnView
            key={i}
            turn={turn}
            streamed={last ? streamed : ''}
            running={last && running}
            conversation={conversation}
            plans={plans}
          />
        )
      })}
    </ol>
  )
}

function TurnView({
  turn,
  streamed,
  running,
  conversation,
  plans,
}: {
  turn: Turn
  streamed: string
  running: boolean
  conversation: string | null
  plans: Plans
}) {
  const read = sources(turn.parts)
  // What is left after the question, in the order it happened; tool calls in a row stand as one list.
  const blocks: ReactNode[] = []
  let tools: ChatItemView[] = []
  // What waits for you is no line among the others: it stands below them, with your answer. Only the
  // running turn's last step can wait, so nothing comes after it.
  const asked = running && conversation ? turn.parts.filter(asks) : []
  // The step's calls are all there before the first asks: the cards come once chiro has looked at each.
  const looking = turn.parts.some((p) => p.kind === 'tool' && p.decision === 'running')
  const flush = () => {
    if (tools.length === 0) return
    const row = tools
    blocks.push(
      <ul className="chat-tools" key={`tools-${blocks.length}`}>
        {row.map((item, j) => (
          <ToolRow key={item.call ?? j} item={item} plan={item.plan ? plans.of(item.plan) : null} />
        ))}
      </ul>,
    )
    tools = []
  }
  for (const item of turn.parts) {
    if (item.kind === 'tool') {
      if (asked.includes(item)) continue
      const proposal = item.tool === 'plan_changes' && item.decision === 'proposed' && item.plan ? plans.of(item.plan) : null
      if (proposal?.plan && item.plan) {
        const id = item.plan
        flush()
        blocks.push(
          <div className="chat-plan" key={`plan-${id}`}>
            <PlanCard plan={proposal.plan} compact onDone={(outcome) => plans.answer(id, outcome)} />
          </div>,
        )
        continue
      }
      tools.push(item)
      continue
    }
    flush()
    if (item.kind === 'answer') {
      blocks.push(
        <div className="chat-answer" key={blocks.length}>
          <Markdown source={item.text ?? ''} />
        </div>,
      )
    } else {
      blocks.push(
        <p className={`chat-note ${item.note === 'failed' ? 'bad' : ''}`} key={blocks.length}>
          <Icon name={item.note === 'failed' ? 'alert' : 'info'} size={15} /> {item.text}
        </p>,
      )
    }
  }
  flush()
  if (asked.length > 0 && !looking && conversation) blocks.push(<WaitingRequests key="asked" items={asked} conversation={conversation} />)
  const waiting =
    running && !streamed && !turn.parts.some((p) => p.kind === 'tool' && (p.decision === 'running' || asks(p)))
  return (
    <li className="chat-turn">
      {turn.question && <p className="chat-question">{turn.question.text}</p>}
      {turn.question?.attached && turn.question.attached.length > 0 && (
        <ul className="chat-chips asked" aria-label="Attached to this question">
          {turn.question.attached.map((one) => (
            <li key={`${one.kind}:${one.target}`} className="chat-chip">
              <Icon name={one.kind === 'folder' ? 'folder' : 'fileText'} size={15} />
              {one.gone ? (
                <span className="chat-chip-name muted">{one.kind === 'folder' ? 'A folder' : 'A document'} no longer in the vault</span>
              ) : (
                <Link className="chat-chip-name" to={one.kind === 'folder' ? vaultUrl({ folder: one.target }) : `/documents/${one.target}`}>
                  <Attached one={one} />
                </Link>
              )}
            </li>
          ))}
        </ul>
      )}
      {blocks}
      {streamed && (
        <div className="chat-answer streaming">
          <Markdown source={streamed} />
        </div>
      )}
      {waiting && (
        <p className="chat-waiting muted" role="status">
          Thinking…
        </p>
      )}
      {!running && read.length > 0 && (
        <div className="chat-sources">
          <h2>Sources</h2>
          <ul>
            {read.map((s) => (
              <li key={s.doc}>
                <Icon name="fileText" size={15} />
                <Link to={`/documents/${s.doc}`}>{s.title ?? 'A document no longer in the vault'}</Link>
                {s.redacted && (
                  <span className="flag" title="The model got its text with personal data replaced.">
                    redacted
                  </span>
                )}
              </li>
            ))}
          </ul>
        </div>
      )}
    </li>
  )
}
