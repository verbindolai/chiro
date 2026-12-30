import { useEffect, useId, useState } from 'react'
import { api, message } from './api.ts'
import { SuggestInput, TagInput } from './combobox.tsx'
import { WHERE, complete, withRule } from './filing.ts'
import { FolderPicker } from './folderpicker.tsx'
import { count } from './format.ts'
import { useLoad } from './hooks.ts'
import { Icon } from './icons.tsx'
import type { FilingCondition, FilingPreview, FilingRule, FilingRules, FolderNode, Vocabulary } from './types.ts'
import { ConfirmDialog, FolderName } from './ui.tsx'

/**
 * A filing rule in a dialog, new or edited: when it applies, what it fills in, and which filed
 * documents it would fit. It saves the rule into the list the server has then.
 */
export function RuleDialog({
  rule: first,
  doc,
  before,
  onSaved,
  onClose,
}: {
  rule: FilingRule
  /** The inbox document it is made from. */
  doc?: string
  /** The rule that decided until now: a new one is checked before it, or it would never win. */
  before?: string | null
  onSaved: (name: string) => void
  onClose: () => void
}) {
  const [rule, setRule] = useState(first)
  const set = (change: Partial<FilingRule>) => setRule((r) => ({ ...r, ...change }))
  const known = useLoad(() => api.get<FilingRules>('/api/filing/rules'), [])
  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const vocabulary = useLoad(() => api.get<Vocabulary>('/api/vocabulary'), [])
  const id = useId()

  async function save(): Promise<string | null> {
    if (!rule.name.trim()) return 'Give the rule a name.'
    if (!complete(rule)) return 'A rule needs a word in each condition, and something to fill in.'
    try {
      // The list as it is now: another tab may have changed it since the dialog opened.
      const now = await api.get<FilingRules>('/api/filing/rules')
      await api.put('/api/filing/rules', { version: now.version, rules: withRule(now.rules, rule, before) })
      onSaved(rule.name.trim())
      return null
    } catch (e) {
      return message(e)
    }
  }

  const conditions = (key: 'conditions' | 'exceptions') =>
    rule[key].map((c, i) => (
      <ConditionFields
        key={i}
        id={`${id}-${key}-${i}`}
        label={key === 'conditions' ? (i === 0 ? 'When' : 'And') : i === 0 ? 'But not if' : 'Or if'}
        condition={c}
        addedBy={known.data?.addedBy ?? []}
        onChange={(next) => set({ [key]: rule[key].map((old, at) => (at === i ? next : old)) })}
        onRemove={
          key === 'conditions' && rule.conditions.length === 1
            ? undefined
            : () => set({ [key]: rule[key].filter((_, at) => at !== i) })
        }
      />
    ))
  const add = (key: 'conditions' | 'exceptions') => set({ [key]: [...rule[key], { where: 'text', any: [] }] })

  return (
    <ConfirmDialog title={first.id ? 'Edit the rule' : 'Make a rule'} confirm="Save the rule" wide form onConfirm={save} onClose={onClose}>
      <div className="rule-form">
        <div className="field">
          <label htmlFor={`${id}-name`}>Name</label>
          <input id={`${id}-name`} value={rule.name} maxLength={200} onChange={(e) => set({ name: e.target.value })} />
        </div>
        {conditions('conditions')}
        {conditions('exceptions')}
        <div className="rule-add">
          <button type="button" className="ghost small" onClick={() => add('conditions')}>
            <Icon name="plus" size={15} />
            Add a condition
          </button>
          <button type="button" className="ghost small" onClick={() => add('exceptions')}>
            <Icon name="plus" size={15} />
            Add an exception
          </button>
        </div>
        <h3>Then fill in</h3>
        <div className="field">
          <label htmlFor={`${id}-folder`}>Folder</label>
          <FolderPicker
            id={`${id}-folder`}
            value={rule.folder ?? ''}
            onChange={(folder) => set({ folder: folder || null, number: null })}
            tree={tree.data ?? null}
          />
          {!rule.folder && rule.number && <p className="field-source">Folder {rule.number} is gone. Pick another one.</p>}
        </div>
        <div className="field">
          <label htmlFor={`${id}-correspondent`}>Correspondent</label>
          <SuggestInput
            id={`${id}-correspondent`}
            value={rule.correspondent ?? ''}
            onChange={(correspondent) => set({ correspondent })}
            terms={vocabulary.data?.correspondents ?? []}
            placeholder="Leave to chiro"
          />
        </div>
        <div className="field">
          <label htmlFor={`${id}-type`}>Type</label>
          <SuggestInput
            id={`${id}-type`}
            value={rule.type ?? ''}
            onChange={(type) => set({ type })}
            terms={vocabulary.data?.types ?? []}
            placeholder="Leave to chiro"
          />
        </div>
        <div className="field">
          <label htmlFor={`${id}-tags`}>Tags</label>
          <TagInput id={`${id}-tags`} tags={rule.tags} onChange={(tags) => set({ tags })} terms={vocabulary.data?.tags ?? []} placeholder="steuer/{year}" />
        </div>
      </div>
      <Preview rule={rule} doc={doc} />
      {!first.id && before && <p>It is checked before your rule “{before}”.</p>}
    </ConfirmDialog>
  )
}

function ConditionFields({
  id,
  label,
  condition,
  addedBy,
  onChange,
  onRemove,
}: {
  id: string
  label: string
  condition: FilingCondition
  addedBy: FilingRules['addedBy']
  onChange: (condition: FilingCondition) => void
  onRemove?: () => void
}) {
  // One a rule names and that is gone since stays in the list, so that it can be taken out.
  const people = [...addedBy, ...condition.any.filter((v) => !addedBy.some((a) => a.value === v)).map((value) => ({ value, name: value }))]
  return (
    <div className="field" role="group" aria-label={label}>
      <label htmlFor={`${id}-where`}>{label}</label>
      <div className="rule-condition">
        <div className="rule-where">
          <select
            id={`${id}-where`}
            value={condition.where}
            onChange={(e) => {
              const where = e.target.value as FilingCondition['where']
              onChange({ where, any: (where === 'added_by') === (condition.where === 'added_by') ? condition.any : [] })
            }}
          >
            {Object.entries(WHERE).map(([value, name]) => (
              <option key={value} value={value}>
                {name}
              </option>
            ))}
          </select>
          {condition.where !== 'added_by' && <span className="muted">has any of</span>}
          {onRemove && (
            <button type="button" className="ghost icon-only" aria-label={`Remove “${label}”`} title="Remove" onClick={onRemove}>
              <Icon name="close" size={16} />
            </button>
          )}
        </div>
        {condition.where === 'added_by' ? (
          <div className="rule-people">
            {people.map((a) => (
              <label key={a.value} className="check">
                <input
                  type="checkbox"
                  checked={condition.any.includes(a.value)}
                  onChange={(e) =>
                    onChange({ ...condition, any: e.target.checked ? [...condition.any, a.value] : condition.any.filter((v) => v !== a.value) })
                  }
                />
                {a.name}
              </label>
            ))}
          </div>
        ) : (
          <>
            <label className="visually-hidden" htmlFor={`${id}-words`}>
              Words
            </label>
            <TagInput
              id={`${id}-words`}
              tags={condition.any}
              onChange={(any) => onChange({ ...condition, any })}
              terms={[]}
              what="word"
              placeholder="A name or words, then Enter"
            />
          </>
        )}
      </div>
    </div>
  )
}

/** What the rule would fit among the filed documents, kept up to date while it is typed. */
function Preview({ rule, doc }: { rule: FilingRule; doc?: string }) {
  const [answer, setAnswer] = useState<FilingPreview | null>(null)
  const [error, setError] = useState<string | null>(null)
  // The name decides nothing, and an unnamed rule can be looked at too.
  const asked = complete(rule) ? JSON.stringify({ rule: { ...rule, name: 'preview' }, doc }) : null
  useEffect(() => {
    if (!asked) return
    let gone = false
    const timer = window.setTimeout(() => {
      api.post<FilingPreview>('/api/filing/rules/preview', JSON.parse(asked)).then(
        (a) => {
          if (gone) return
          setAnswer(a)
          setError(null)
        },
        (e) => !gone && setError(message(e)),
      )
    }, 400)
    return () => {
      gone = true
      window.clearTimeout(timer)
    }
  }, [asked])
  if (!asked) return null
  if (error) return <p role="status">{error}</p>
  if (!answer) return <p role="status">Looking for documents it fits…</p>
  const elsewhere = answer.matches - answer.inFolder
  return (
    <>
      {answer.local && (
        <p className="rule-local">
          <Icon name="lock" size={15} />
          This folder is never shown to cloud clients, so documents the rule fits are not sent to the cloud classifier.
        </p>
      )}
      <div className="surface rule-preview" role="status">
        <strong>{answer.matches === 0 ? 'Fits no filed document' : `Fits ${count(answer.matches, 'filed document')}`}</strong>
        {doc && answer.fitsDoc === false && <p className="rule-misses">It does not fit the document it is made from. Check the words.</p>}
        {rule.folder && answer.inFolder > 0 && (
          <p>
            {answer.inFolder} {answer.inFolder === 1 ? 'is' : 'are'} already in <FolderName path={rule.folder} />.
          </p>
        )}
        {rule.folder && elsewhere > 0 && (
          <>
            <p>{elsewhere === 1 ? '1 is elsewhere:' : `${elsewhere} are elsewhere${elsewhere > answer.elsewhere.length ? ', such as' : ''}:`}</p>
            <ul>
              {answer.elsewhere.map((d) => (
                <li key={d.id}>
                  {/* In a tab of its own: the rule stays as it is typed. */}
                  <a href={`/documents/${d.id}`} target="_blank" rel="noopener">
                    {d.title}
                  </a>{' '}
                  in <FolderName path={d.folder} />
                </li>
              ))}
            </ul>
          </>
        )}
        {answer.byTitle > 0 && (
          <p>
            {count(answer.byTitle, 'filed document')} could be checked by title and correspondent only
            {answer.encrypted > 0 && `, ${answer.encrypted === answer.byTitle ? '' : `${answer.encrypted} of them `}because they are encrypted`}.
          </p>
        )}
        <p>Only new documents follow the rule. Nothing that is filed moves.</p>
      </div>
    </>
  )
}
