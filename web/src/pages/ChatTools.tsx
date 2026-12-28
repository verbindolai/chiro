import type { ReactNode } from 'react'
import type { PlanState } from '../chat.ts'
import { count } from '../format.ts'
import { Icon, type IconName } from '../icons.tsx'
import type { ChatItemView, PlanView } from '../types.ts'
import { Link } from '../ui.tsx'
import { DocName } from './ChatParts.tsx'

/** What the page knows about the plans the model proposed: where each stands, and what you answered here. */
export type Plans = {
  of: (id: string) => { state: PlanState; plan: PlanView | null; answered: 'applied' | 'rejected' | null }
  answer: (id: string, outcome: 'applied' | 'rejected') => void
}

/** A tool call in a line: what the model asked chiro for and what chiro decided. */
export function ToolRow({ item, plan }: { item: ChatItemView; plan: ReturnType<Plans['of']> | null }) {
  const said = toolWords(item, plan)
  return (
    <li className={`chat-tool ${said.tone ?? ''}`}>
      <Icon name={said.icon} size={15} />
      <span>{said.words}</span>
    </li>
  )
}

type ToolWords = { icon: IconName; words: ReactNode; tone?: 'wait' | 'bad' | 'running' }

function toolWords(item: ChatItemView, plan: ReturnType<Plans['of']> | null): ToolWords {
  const args = item.args ?? {}
  const arg = (key: string) => (typeof args[key] === 'string' && args[key] ? (args[key] as string) : null)
  const running = item.decision === 'running'
  const failed = item.decision === 'failed' || item.decision === 'refused'
  const results = item.results !== undefined && item.results !== null ? `, ${count(item.results, 'result')}` : ''
  const tone = running ? 'running' : undefined
  switch (item.tool) {
    case 'search': {
      const query = arg('query')
      const folder = arg('folder')
      const what = (
        <>
          {query ? <> for <Quoted text={query} /></> : null}
          {folder && <> in <Quoted text={folder} /></>}
        </>
      )
      if (failed) return { icon: 'search', words: <>Searched{what}: that did not work</>, tone: 'bad' }
      return { icon: 'search', words: running ? <>Searching{what}…</> : <>Searched{what}{results}</>, tone }
    }
    case 'browse': {
      const folder = arg('folder')
      const where = folder ? <Quoted text={folder} /> : 'the top level'
      if (failed) return { icon: 'folder', words: <>Browsed {where}: that did not work</>, tone: 'bad' }
      return { icon: 'folder', words: running ? <>Browsing {where}…</> : <>Browsed {where}{results}</>, tone }
    }
    case 'recent':
      return { icon: 'history', words: running ? 'Listing recent documents…' : `Listed recent documents${results}`, tone }
    case 'vault_info':
      return { icon: 'info', words: running ? 'Looking at what it may see…' : 'Looked at what it may see', tone }
    case 'get_metadata':
      if (running) return { icon: 'file', words: 'Looking up a document…', tone }
      if (item.decision === 'hidden') return { icon: 'file', words: 'Asked about a document it may not see', tone: 'bad' }
      if (failed) return { icon: 'file', words: 'Asked about a document chiro does not have', tone: 'bad' }
      return { icon: 'file', words: <>Looked up <DocName item={item} /></> }
    case 'get_document':
    case 'reveal': {
      const clear = item.tool === 'reveal'
      const icon: IconName = clear ? 'eye' : 'fileText'
      const read = clear ? <>see values in clear in <DocName item={item} /></> : <>read <DocName item={item} /></>
      switch (item.decision) {
        case 'running':
          return { icon, words: clear ? 'Asking for values in clear…' : 'Reading a document…', tone }
        case 'released':
          return { icon, words: <>Read <DocName item={item} /></> }
        case 'redacted':
          return { icon, words: <>Read <DocName item={item} />, with personal data replaced</> }
        case 'approved':
          return { icon, words: <>Read <DocName item={item} />, which you approved</> }
        case 'revealed':
          return { icon, words: <>Saw values in clear in <DocName item={item} />, which you approved</> }
        case 'approval_required':
          return {
            icon: 'approvals',
            // What the call ended with: you had not answered then. Whether the request still waits, Approvals says.
            words: (
              <>
                Asked to {read}. That needs your approval, and the answer went on without it: <Link to="/requests">Approvals</Link>
              </>
            ),
            tone: 'wait',
          }
        case 'denied':
          return { icon, words: <>Asked to {read}. You denied it</>, tone: 'bad' }
        case 'hidden':
          return { icon, words: 'Asked for a document it may not see', tone: 'bad' }
        default:
          return { icon, words: <>Asked to {read}: that did not work</>, tone: 'bad' }
      }
    }
    case 'plan_changes':
      if (running) return { icon: 'plans', words: 'Proposing changes…', tone }
      if (item.decision === 'proposed') {
        // A plan that waits stands as a card; this line is for one that is answered, or not known yet.
        if (plan?.answered === 'rejected') return { icon: 'plans', words: 'Proposed changes. You rejected them; nothing changed' }
        if (plan?.answered === 'applied' || plan?.state === 'applied') {
          return {
            icon: 'plans',
            words: (
              <>
                Proposed changes, which you applied: <Link to="/plans?tab=applied">Applied plans</Link>
              </>
            ),
          }
        }
        if (plan?.state === 'gone') {
          return { icon: 'plans', words: 'Proposed changes. They no longer wait: rejected, or expired unanswered' }
        }
        return {
          icon: 'plans',
          words: (
            <>
              Proposed changes. Nothing changes until you apply them: <Link to="/plans">Plans</Link>
            </>
          ),
          tone: 'wait',
        }
      }
      return { icon: 'plans', words: 'Wanted to propose changes; chiro did not take them', tone: 'bad' }
    case 'get_plan':
      return { icon: 'plans', words: running ? 'Checking on a plan it proposed…' : 'Checked on a plan it proposed', tone }
    default:
      return { icon: 'plug', words: <code>{item.tool ?? 'tool'}</code>, tone: failed ? 'bad' : tone }
  }
}

/** The model's own words, in quotes and cut at 80 characters: data, shown as text. */
function Quoted({ text }: { text: string }) {
  const short = text.length > 80 ? `${text.slice(0, 80)}…` : text
  return <q title={text.length > 80 ? text : undefined}>{short}</q>
}
