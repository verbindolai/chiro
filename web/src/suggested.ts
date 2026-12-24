import type { InboxDoc } from './types.ts'

/** What the inbox's form holds. */
export type FormValues = { folder: string; title: string; date: string; correspondent: string; type: string; tags: string[] }

/** The form's values as chiro suggests them for [item]; [today] where no date is known. */
export function suggestedValues(item: Pick<InboxDoc, 'doc' | 'suggestion'>, today: string): FormValues {
  const s = item.suggestion
  return {
    folder: s?.folder ?? '',
    title: s?.title ?? item.doc.title,
    date: s?.date ?? item.doc.date ?? today,
    correspondent: s?.correspondent ?? '',
    type: s?.type ?? '',
    tags: s?.tags ?? [],
  }
}

/**
 * The form after a new suggestion came in: each field still as [before] suggested it takes the
 * [after] value, and one the owner changed stays as they left it.
 */
export function mergeSuggested(values: FormValues, before: FormValues, after: FormValues): FormValues {
  const pick = <K extends keyof FormValues>(key: K): FormValues[K] =>
    JSON.stringify(values[key]) === JSON.stringify(before[key]) ? after[key] : values[key]
  return {
    folder: pick('folder'),
    title: pick('title'),
    date: pick('date'),
    correspondent: pick('correspondent'),
    type: pick('type'),
    tags: pick('tags'),
  }
}

/** What the owner changed in a document's form and has not filed yet. */
export type Draft = {
  values: FormValues
  /** The suggestion the values were changed from: the fields still as it said follow a newer one. */
  from: FormValues
  /** The tier chosen for a new folder; empty: inherited. */
  tier: string
}

/** What the form shows: the [suggested] values, with what the owner changed in [draft] kept. */
export function draftValues(draft: Draft | undefined, suggested: FormValues): FormValues {
  return draft ? mergeSuggested(draft.values, draft.from, suggested) : suggested
}

/** [draft] after the owner changed [change] in the form that showed [suggested]; undefined once nothing differs from it. */
export function changeDraft(
  draft: Draft | undefined,
  suggested: FormValues,
  change: Partial<FormValues> & { tier?: string },
): Draft | undefined {
  const { tier = draft?.tier ?? '', ...fields } = change
  const values = { ...draftValues(draft, suggested), ...fields }
  if (tier === '' && JSON.stringify(values) === JSON.stringify(suggested)) return undefined
  return { values, from: suggested, tier }
}

/** The form's values as the server files them. */
export function fileRequest(values: FormValues, folderTier: string | null) {
  return {
    folder: values.folder.trim(),
    title: values.title.trim(),
    date: values.date,
    correspondent: values.correspondent.trim() || null,
    type: values.type.trim() || null,
    tags: values.tags,
    folderTier,
  }
}

/**
 * The drafts by document id, in this page's memory only: they last while the owner moves between
 * documents and pages, and go with a reload or a sign-out.
 */
let kept: Record<string, Draft> = {}

export const keptDrafts = () => kept

/** Whether a document in the inbox has changes that are not filed. */
export const hasDrafts = () => Object.keys(kept).length > 0

export function keepDrafts(drafts: Record<string, Draft>) {
  kept = drafts
}

export function forgetDrafts() {
  kept = {}
}
