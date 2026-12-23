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
