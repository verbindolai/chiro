// The Policies page as a form: what the owner types, and the request it becomes.
import { count } from './format.ts'
import type { PoliciesAnswer, PolicySettings, RuleView, TierView } from './types.ts'

/** One rule as the form holds it: the text in each field. */
export type RuleDraft = {
  /** For React only; never sent. */
  key: number
  name: string
  tags: string
  types: string
  correspondents: string
  paths: string
  /** A tier's id, or '' for no tier change. */
  tier: string
  /** Years, or '' for none. */
  holdYears: string
}

export type PolicyDraft = {
  settings: PolicySettings
  tiers: TierView[]
  rules: RuleDraft[]
}

/** What `PUT /api/policies/form` takes; a part left out stays as the file has it. */
export type PolicyFormRequest = {
  sha256: string
  settings: PolicySettings
  tiers?: TierView[]
  rules?: {
    name: string
    tags: string[]
    types: string[]
    correspondents: string[]
    paths: string[]
    tier: string | null
    holdYears: number | null
  }[]
}

/** What a client gets of a tier's text without a value in clear: the releases with placeholders. */
const REDACTING = ['redacted', 'approve_redacted']

/** Whether some client gets [tier]'s text redacted, so it may ask for single values. */
export function redacts(tier: Pick<TierView, 'local' | 'cloud'>): boolean {
  return REDACTING.includes(tier.local) || REDACTING.includes(tier.cloud)
}

/**
 * The values of a comma-separated field. A comma inside `{…}` belongs to a glob such as
 * `{a,b}`, and one inside double quotes to the value: `"Nord, Süd", Ost` is two values. In
 * quotes, `""` is a quote.
 */
export function splitList(text: string): string[] {
  const values: string[] = []
  let current = ''
  let depth = 0
  let quoted = false
  for (let i = 0; i < text.length; i++) {
    const ch = text[i]
    if (quoted) {
      if (ch === '"' && text[i + 1] === '"') {
        current += '"'
        i++
      } else if (ch === '"') {
        quoted = false
      } else {
        current += ch
      }
    } else if (ch === '"' && current.trim() === '') {
      quoted = true
      current = ''
    } else if (ch === ',' && depth === 0) {
      values.push(current.trim())
      current = ''
    } else {
      if (ch === '{') depth++
      if (ch === '}' && depth > 0) depth--
      current += ch
    }
  }
  values.push(current.trim())
  return values.filter((v) => v !== '')
}

/** [values] as one field's text; a value that would not read back alone is quoted. */
export function joinList(values: string[]): string {
  return values
    .map((v) => {
      const back = splitList(v)
      return back.length === 1 && back[0] === v ? v : `"${v.replaceAll('"', '""')}"`
    })
    .join(', ')
}

let nextKey = 1

export function emptyRule(): RuleDraft {
  return { key: nextKey++, name: '', tags: '', types: '', correspondents: '', paths: '', tier: '', holdYears: '' }
}

function ruleDraft(r: RuleView): RuleDraft {
  return {
    key: nextKey++,
    name: r.name,
    tags: joinList(r.tags ?? []),
    types: joinList(r.types ?? []),
    correspondents: joinList(r.correspondents ?? []),
    paths: joinList(r.paths ?? []),
    tier: r.tier ?? '',
    holdYears: r.holdYears ? String(r.holdYears) : '',
  }
}

/** The form as the file has it. */
export function draftOf(p: PoliciesAnswer): PolicyDraft {
  return {
    settings: { ...p.settings, searchModel: p.settings.searchModel ?? 'idle' },
    tiers: p.tiers.map((t) => ({ id: t.id, name: t.name, local: t.local, cloud: t.cloud, reveal: t.reveal ?? false, encryption: t.encryption ?? false, offline: t.offline ?? undefined })),
    rules: p.rules.map(ruleDraft),
  }
}

/** A whole number of years, 0 for something else (the server then says what it takes); null for none. */
function years(text: string): number | null {
  if (text.trim() === '') return null
  const n = Number(text)
  return Number.isInteger(n) ? n : 0
}

/** The request [d] makes; the parts the form cannot write back ([p]'s `formLimits`) are left out. */
export function requestOf(d: PolicyDraft, p: PoliciesAnswer): PolicyFormRequest {
  const limits = p.formLimits ?? {}
  return {
    sha256: p.sha256,
    settings: d.settings,
    tiers: limits.tiers ? undefined : d.tiers.map((t) => ({ id: t.id, name: t.name, local: t.local, cloud: t.cloud, reveal: t.reveal ?? false, encryption: t.encryption ?? false, offline: t.offline ?? undefined })),
    rules: limits.rules
      ? undefined
      : d.rules.map((r) => ({
          name: r.name,
          tags: splitList(r.tags),
          types: splitList(r.types),
          correspondents: splitList(r.correspondents),
          paths: splitList(r.paths),
          tier: r.tier === '' ? null : r.tier,
          holdYears: years(r.holdYears),
        })),
  }
}

/** "a, b or c". */
function either(values: string[]): string {
  return values.length < 2 ? values.join('') : `${values.slice(0, -1).join(', ')} or ${values[values.length - 1]}`
}

/** Which documents a rule applies to, in words: every condition that is set has to hold, by any of its values. */
export function ruleApplies(r: RuleDraft): string {
  const parts = [
    [r.tags, 'Tag'],
    [r.types, 'Type'],
    [r.correspondents, 'Correspondent'],
    [r.paths, 'Path'],
  ]
    .map(([text, label]) => ({ label, values: splitList(text) }))
    .filter((c) => c.values.length > 0)
    .map((c, i) => `${i === 0 ? c.label : c.label.toLowerCase()} ${either(c.values)}`)
  return parts.length > 0 ? parts.join(', and ') : 'Applies to no document yet'
}

/** What else holds at a tier, beside what clients get. */
export function tierExtras(t: TierView, offline: boolean, encryptionOff: boolean): string {
  const says = [
    t.reveal && 'single values on request',
    t.encryption && (encryptionOff ? 'encrypted once encryption is on' : 'encrypted'),
    offline && t.offline && 'offline access',
  ].filter((w): w is string => !!w)
  const text = says.join(', ')
  return text.charAt(0).toUpperCase() + text.slice(1)
}

const ASK_METADATA: Record<string, string> = {
  minimal: 'their id, type, date and folder',
  title: 'their id, type, date, folder and title',
  full: 'all their metadata',
}

/** Each group of settings as one line. */
export function settingLines(s: PolicySettings, tiers: TierView[]): Record<'defaults' | 'waiting' | 'limits' | 'search', string> {
  const tier = tiers.find((t) => t.id === s.defaultTier)?.name ?? s.defaultTier
  return {
    defaults: `${tier} where no folder sets a tier. Trash is deleted after ${count(s.trashRetentionDays, 'day')}.`,
    waiting: `A client’s search ${s.askSearch === 'none' ? 'doesn’t find them' : 'finds them by their text'}. It sees ${ASK_METADATA[s.askSearchMetadata] ?? s.askSearchMetadata}.`,
    limits: `${count(s.bulkBrakeDocuments, 'document')}, ${s.bulkBrakeKilobytes} KB of text, ${count(s.bulkBrakeReveals, 'request')} for single values.`,
    search: s.searchModel === 'keep' ? 'The search model is always loaded.' : 'The search model is unloaded when idle.',
  }
}
