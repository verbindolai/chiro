import type { IconName } from './icon-shapes.ts'
import type { DocSummary, ScriptGroup } from './types.ts'

// Formatting for dates, sizes and folder names.

/** What runs here: a release by its number, any other build with the commit it was made from. */
export function buildName(version?: string | null, commit?: string | null): string {
  if (!version) return ''
  if (/^\d/.test(version) || !commit || commit === 'unknown') return version
  return `${version} (${commit.slice(0, 7)})`
}

export function formatDate(value?: string | null): string {
  if (!value) return ''
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  if (/^\d{4}-\d{2}-\d{2}$/.test(value)) return d.toLocaleDateString(undefined, { dateStyle: 'medium' })
  return d.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })
}

/** How long ago (or how soon), in English like the rest of the app: dates follow the browser, sentences do not. */
export function relative(value?: string | null): string {
  if (!value) return ''
  const d = new Date(value)
  const seconds = (Date.now() - d.getTime()) / 1000
  if (Number.isNaN(seconds)) return value
  const rtf = new Intl.RelativeTimeFormat('en', { numeric: 'auto' })
  const steps: [number, Intl.RelativeTimeFormatUnit][] = [
    [60, 'second'],
    [60, 'minute'],
    [24, 'hour'],
    [30, 'day'],
    [12, 'month'],
  ]
  let amount = -seconds
  for (const [size, unit] of steps) {
    if (Math.abs(amount) < size) return rtf.format(Math.round(amount), unit)
    amount /= size
  }
  return rtf.format(Math.round(amount), 'year')
}

/** A number grouped as the reader writes it: "12,480" in English, "12.480" in German. Only tests name a [locale]. */
export function grouped(n: number, locale?: string): string {
  return n.toLocaleString(locale, { maximumFractionDigits: 1 })
}

/** A number with its noun: "1 document", "6 documents"; [plural] where adding an s is wrong. */
export function count(n: number, noun: string, plural = `${noun}s`, locale?: string): string {
  return `${grouped(n, locale)} ${n === 1 ? noun : plural}`
}

/** A document type as people write it: `bank-statement` reads "Bank statement". The vault keeps the id. */
export function typeName(type: string): string {
  const words = type.replace(/[-_]+/g, ' ').trim()
  return words.charAt(0).toUpperCase() + words.slice(1)
}

/** Who did something, for a sentence: the owner is "you". */
export function byWhom(by?: string | null): string {
  return by === 'user' ? 'you' : (by ?? '')
}

/** A size in the unit that fits it: "812 KB", "1.5 MB", or "1,5 MB" for a German reader. */
export function bytes(n?: number | null, locale?: string): string {
  if (n === undefined || n === null) return ''
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${grouped(Math.round(n / 1024), locale)} KB`
  if (n < 1024 * 1024 * 1024) return `${grouped(n / 1024 / 1024, locale)} MB`
  return `${grouped(n / 1024 / 1024 / 1024, locale)} GB`
}

/** The last segment of a vault path, without the Johnny.Decimal number. */
export function folderName(path: string): string {
  return path.split('/').pop() ?? path
}

/**
 * A Johnny.Decimal folder name split into its number and its name: `11.01 Hanse Direktbank`,
 * `12 Rechnungen`, `10-19 Finanzen`. Anything else is all name.
 */
export function splitFolderName(name: string): { number: string | null; label: string } {
  const m = /^(\d\d-\d\d|\d\d\.\d\d|\d\d)\s+(.+)$/.exec(name)
  return m ? { number: m[1], label: m[2] } : { number: null, label: name }
}

/**
 * The Johnny.Decimal area a vault path lies in, 0 to 9: the first digit of its first part
 * (`10-19 Finanzen/…` is 1, `40-49 Gesundheit` is 4). Null outside the scheme. The area's colour
 * is a small tab beside its numbers.
 */
export function areaOf(path: string | null | undefined): number | null {
  const m = /^(\d)\d(?:-\d\d|\.\d\d)?(?:\s|$)/.exec(path ?? '')
  return m ? Number(m[1]) : null
}

/** What kind of file a document is: the icon and the short name its tile shows. */
export function fileKind(doc: Pick<DocSummary, 'fileName' | 'kind' | 'encrypted'>): { icon: IconName; ext: string } {
  // An encrypted file by the name it had: `letter.pdf.age` is a PDF with a lock.
  const name = doc.encrypted ? doc.fileName.replace(/\.age$/i, '') : doc.fileName
  const ext = name.includes('.') ? name.split('.').pop()!.toLowerCase() : ''
  if (doc.encrypted) return { icon: 'lock', ext }
  if (doc.kind === 'markdown' || ext === 'md' || ext === 'txt') return { icon: 'fileText', ext: ext || 'md' }
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'heic', 'heif', 'tif', 'tiff', 'bmp'].includes(ext)) return { icon: 'image', ext }
  return { icon: 'file', ext }
}

/** The files the server draws a picture of: a PDF's first page, or an image. */
const DRAWN = /\.(pdf|png|jpe?g|gif|bmp|tiff?)$/i

export function hasThumb(doc: Pick<DocSummary, 'id' | 'fileName' | 'encrypted'>): boolean {
  // The server cannot draw what it cannot read.
  return !!doc.id && !doc.encrypted && DRAWN.test(doc.fileName)
}

/** ⌘K on a Mac, Ctrl K elsewhere: the search palette's key, as its button shows it. */
export const PALETTE_KEY = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent) ? '⌘K' : 'Ctrl K'

/**
 * A document is in quarantine while a check's flag is on it: every client needs the
 * owner's approval to read it, whatever its tier.
 */
export function isQuarantined(doc: { flags: string[] }): boolean {
  return doc.flags.length > 0
}

/** A flag's name, as people write it. */
export const FLAG_NAMES: Record<string, string> = {
  injection_suspect: 'Injection suspect',
  hidden_text: 'Hidden text',
  javascript: 'JavaScript',
}

/** What a flag means, in plain words. */
export const FLAG_WORDS: Record<string, string> = {
  injection_suspect: 'Text that reads like instructions to an AI model',
  hidden_text: 'Text in the PDF that a reader does not see',
  javascript: 'JavaScript in the PDF',
}

/** The flags "Not an attack" clears; `javascript` stays. */
export const CLEARABLE = ['injection_suspect', 'hidden_text']

/** The flags of [flags] that "Not an attack" clears. */
export function clearable(flags: string[]): string[] {
  return flags.filter((f) => CLEARABLE.includes(f))
}

/** "286 scripts, used 1751 times": how many different ones a PDF has. */
export function scriptsLine(groups: ScriptGroup[], more = 0): string {
  const uses = groups.reduce((n, g) => n + g.uses, 0)
  const different = more + groups.reduce((n, g) => n + 1 + (g.alike?.length ?? 0), 0)
  // What is not shown has uses of its own, which nobody counted here.
  if (more > 0 || uses === different) return count(different, 'script')
  return `${count(different, 'script')}, used ${grouped(uses)} times`
}

/** "Used 1750 times, when you click a link". */
export function scriptLine(g: ScriptGroup): string {
  const often = g.uses === 1 ? 'Used once' : `Used ${grouped(g.uses)} times`
  return `${often}, ${g.runs?.length ? g.runs.join(' and ') : 'chiro can’t tell what runs it'}`
}

const TIER_NAMES: Record<string, string> = { open: 'Open', redacted: 'Redacted', ask: 'Ask', sealed: 'Sealed' }

/** A tier's name as the app shows it: the default tiers capitalised, any other by its id. */
export function tierName(tier: string): string {
  return TIER_NAMES[tier] ?? tier
}

/**
 * A folder note's processing settings in the app's words. The vault keeps
 * its own keys: `ocr: off`, `search: metadata`, `injection: patterns`.
 */
export const FOLDER_PROCESSING = {
  ocrOff: {
    label: 'No OCR',
    chip: 'no OCR',
    help: 'You can’t search the text of scans. Useful for long scans that you don’t need to search.',
  },
  searchMetadata: {
    label: 'Search titles and tags only',
    chip: 'search: titles and tags',
    help: 'You find documents by title, sender, type, folder and tags, but not by their text. Useful for books.',
  },
  injectionPatterns: {
    label: 'Quick injection check only',
    chip: 'quick injection check',
    help: 'Faster, but finds less. Useful for documents you trust, such as books you bought.',
  },
  backupExclude: {
    label: 'Leave out of backups',
    chip: 'not in backups',
    help: 'New backups don’t contain this folder.',
  },
} as const

/** The processing settings, in the order they show. */
export const FOLDER_PROCESSING_KEYS = Object.keys(FOLDER_PROCESSING) as FolderProcessing[]

export type FolderProcessing = keyof typeof FOLDER_PROCESSING

/** What a tier gives a client, in words. */
export const RELEASE: Record<string, string> = {
  full: 'Full text',
  redacted: 'Redacted text',
  approve: 'After you approve',
  approve_redacted: 'After you approve, redacted',
  deny: 'Never',
}
