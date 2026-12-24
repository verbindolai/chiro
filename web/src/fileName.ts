// File names as chiro builds them, the same as FileNames.kt in the server.

const FORBIDDEN = '\\/:*?"<>|#^[]'
const MAX = 100

/** `YYYY-MM-DD Correspondent - Title.ext`, with the ending of [current]; a date or ending in the title is not repeated. */
export function canonicalName(date: string, correspondent: string, title: string, current: string): string {
  const dot = current.lastIndexOf('.')
  const ending = dot < 0 ? '' : current.slice(dot).toLowerCase()
  let words = title.trim()
  if (ending && words.toLowerCase().endsWith(ending)) words = words.slice(0, -ending.length).trimEnd() || words
  const leading = /^(\d{4}-\d{2}-\d{2})[\s_]+(?:-\s+)?(?!\d{4}-\d{2}-\d{2})(?=[^\s_-])/.exec(words)
  if (leading?.[1] === date) words = words.slice(leading[0].length)
  const sender = correspondent.trim() ? `${correspondent} - ` : ''
  let base = [...`${date} ${sender}${words}`]
    .map((c) => (FORBIDDEN.includes(c) || c < ' ' ? '-' : c))
    .join('')
    .normalize('NFC')
    .replace(/^[ .]+|[ .]+$/g, '')
  if (base.length > MAX) base = `${base.slice(0, MAX - 1).replace(/[\uD800-\uDBFF]$/, '').replace(/[ .-]+$/, '')}…`
  return base + ending
}

/** Whether [bytes] are an age file themselves, binary or armored. */
export function isAgeFile(bytes: Uint8Array): boolean {
  const start = new TextDecoder().decode(bytes.subarray(0, 40))
  return start.startsWith('age-encryption.org/') || start.startsWith('-----BEGIN AGE ENCRYPTED FILE-----')
}
