import type { FilingCondition, FilingResults, FilingRule, FilingRules, FilingSource, Tally } from './types.ts'

/** The page of the owner's filing rules. */
export const FILING = '/inbox/filing'

export const WHERE: Record<FilingCondition['where'], string> = {
  head: 'File name or letterhead',
  text: 'Whole text',
  added_by: 'Added by',
}

/** A rule with nothing in it yet. */
export const emptyRule = (): FilingRule => ({
  name: '',
  conditions: [{ where: 'head', any: [] }],
  exceptions: [],
  tags: [],
})

/** A rule for letters like the one whose form holds [values]: its sender in the letterhead, its folder and sender filled in. */
export function ruleFrom(values: { folder: string; correspondent: string }): FilingRule {
  const sender = values.correspondent.trim()
  return {
    ...emptyRule(),
    name: sender ? `${sender} letters` : '',
    conditions: [{ where: 'head', any: sender ? [sender] : [] }],
    folder: values.folder,
    correspondent: sender || null,
  }
}

/** Whether chiro can say what [rule] fits: every condition has a word, and it fills something in. */
export function complete(rule: FilingRule): boolean {
  return (
    [...rule.conditions, ...rule.exceptions].every((c) => c.any.length > 0) &&
    rule.conditions.length > 0 &&
    Boolean(rule.folder || rule.number || rule.type?.trim() || rule.correspondent?.trim() || rule.tags.length)
  )
}

/** "A, B or C". */
export function anyOf(words: string[]): string {
  return words.length < 2 ? words.join('') : `${words.slice(0, -1).join(', ')} or ${words[words.length - 1]}`
}

/** [rule]'s conditions as a sentence without its end: “File name or letterhead has “Allbund”, but not if …”. */
export function inWords(rule: FilingRule, addedBy: FilingRules['addedBy']): string {
  const one = (c: FilingCondition) =>
    c.where === 'added_by'
      ? `added by ${anyOf(c.any.map((v) => addedBy.find((a) => a.value === v)?.name ?? v))}`
      : `${c.where === 'head' ? 'file name or letterhead' : 'text'} has ${anyOf(c.any.map((w) => `“${w}”`))}`
  const when = rule.conditions.map(one).join(', and ')
  const not = rule.exceptions.map(one).join(' or ')
  const words = not ? `${when}, but not if ${not}` : when
  return words.charAt(0).toUpperCase() + words.slice(1)
}

/** [rules] with [rule] saved: in its place, before the one named [before], or last. */
export function withRule(rules: FilingRule[], rule: FilingRule, before?: string | null): FilingRule[] {
  if (rule.id && rules.some((r) => r.id === rule.id)) return rules.map((r) => (r.id === rule.id ? rule : r))
  const at = before ? rules.findIndex((r) => r.name === before) : -1
  return at < 0 ? [...rules, rule] : [...rules.slice(0, at), rule, ...rules.slice(at)]
}

/** [rules] with the one at [from] moved by [by] places. */
export function movedRule(rules: FilingRule[], from: number, by: number): FilingRule[] {
  const next = [...rules]
  const [rule] = next.splice(from, 1)
  if (rule) next.splice(from + by, 0, rule)
  return next
}

/** The sources of suggestions as the owner knows them. */
export const SOURCES: Record<FilingSource['source'], string> = {
  builtin: 'chiro on this server',
  classifier: 'Cloud classifier',
  rule: 'Your rules',
}

/** "11 of 12"; a dash where nothing was suggested. */
export const ofAll = (t: Tally): string => (t.of ? `${t.right} of ${t.of}` : '–')

/** "Dec 2026" for `2026-12`. */
export function monthName(month: string, locale?: string): string {
  const [year, m] = month.split('-').map(Number)
  return new Date(year, m - 1, 1).toLocaleDateString(locale, { month: 'short', year: 'numeric' })
}

/** What became of the suggestions that were not right, in a sentence or two; empty when all were. */
export function missed(r: Pick<FilingResults, 'changed' | 'none'>): string {
  return [
    r.changed && `You changed the folder of ${r.changed}.`,
    r.none && `${r.none} had no suggestion.`,
  ]
    .filter(Boolean)
    .join(' ')
}
