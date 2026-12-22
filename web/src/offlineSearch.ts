import { fold } from './match.ts'
import { availability, type Entry } from './offlineStore.ts'

export type Filter = { text: string; folder: string; type: string; here: boolean }

const written = new WeakMap<Entry, string>()

/** What a search looks through: what the catalog says about a document, not what its file says. */
function words(d: Entry) {
  let text = written.get(d)
  if (text === undefined) {
    text = fold([d.title, d.correspondent, d.folder, d.fileName, d.date, d.type?.replace(/[-_]+/g, ' '), ...(d.tags ?? []), !d.encrypted && d.notes].filter(Boolean).join('\n'))
    written.set(d, text)
  }
  return text
}

/** The documents with every word of the text, titles that have them first, then the newest. */
export function searchDocuments(documents: Entry[], { text, folder, type, here }: Filter): Entry[] {
  const terms = fold(text).split(/\s+/).filter(Boolean)
  const found = documents.filter((d) =>
    (!folder || d.folder === folder || d.folder.startsWith(folder + '/')) &&
    (!type || d.type === type) &&
    (!here || ['ready', 'stale'].includes(availability(d))) &&
    terms.every((term) => words(d).includes(term)))
  const titled = new Map(found.map((d) => [d, terms.length > 0 && terms.every((term) => fold(d.title).includes(term))]))
  return found.sort((a, b) =>
    Number(titled.get(b)) - Number(titled.get(a)) || (b.date ?? '').localeCompare(a.date ?? '') || a.title.localeCompare(b.title))
}

/** Every folder a document lies in or under, in the vault's order. */
export function foldersOf(documents: Entry[]): string[] {
  const all = new Set<string>()
  for (const d of documents) {
    const parts = d.folder.split('/')
    parts.forEach((_, i) => all.add(parts.slice(0, i + 1).join('/')))
  }
  return [...all].sort((a, b) => a.localeCompare(b))
}

/** What stands beside a document that does not simply open here. */
export const AVAILABILITY: Record<ReturnType<typeof availability>, { label: string; help: string }> = {
  ready: { label: 'On this device', help: 'Opens without a connection.' },
  stale: { label: 'Older copy', help: 'Opens without a connection, but there is a newer version on the server.' },
  missing: { label: 'Needs connection', help: 'The file is not on this device.' },
  unsupported: { label: 'No preview', help: 'The file is on this device, but chiro cannot show this type.' },
}
