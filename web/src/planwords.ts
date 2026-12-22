import type { AppliedOp, OpView } from './types.ts'

// What a plan does, in the words of the Plans page: a heading for each kind of change, what follows
// from it, and the changes sorted so that the same thing is said once.

type Words = {
  one: string
  /** `#` is the number. */
  many: string
  /** The kind beside a single change, where a document has several. */
  label: string
  /** What follows from it, where the heading does not say it: for one, and for several. */
  note?: [one: string, many: string]
  /** What happened, after the document's name on the Applied tab. */
  done: string
}

const WORDS: Record<string, Words> = {
  move: { one: 'Move a document', many: 'Move # documents', label: 'Folder', done: 'moved' },
  rename: { one: 'Rename a document', many: 'Rename # documents', label: 'New name', done: 'renamed' },
  set_metadata: { one: 'Change the details of a document', many: 'Change the details of # documents', label: 'Details', done: 'changed' },
  suggest: { one: 'Update a filing suggestion', many: 'Update # filing suggestions', label: 'Suggestion', note: ['chiro updates where it would file it.', 'chiro updates where it would file them.'], done: 'filing suggestion updated' },
  trash: { one: 'Move a document to the trash', many: 'Move # documents to the trash', label: 'Trash', note: ['It goes to the trash.', 'They go to the trash.'], done: 'moved to the trash' },
  restore: { one: 'Restore a document from the trash', many: 'Restore # documents from the trash', label: 'Folder', done: 'restored' },
  create_note: { one: 'Create a note', many: 'Create # notes', label: 'Folder', done: 'created' },
  edit_note: { one: 'Edit the notes of a document', many: 'Edit the notes of # documents', label: 'Notes', done: 'notes edited' },
  adopt: { one: 'Start a notes file for a document', many: 'Start notes files for # documents', label: 'Notes file', done: 'notes file started' },
  unadopt: {
    one: 'Remove the notes file of a document',
    many: 'Remove the notes files of # documents',
    label: 'Notes file',
    note: ['The document itself stays.', 'The documents themselves stay.'],
    done: 'notes file removed',
  },
  import: { one: 'Import a document', many: 'Import # documents', label: 'Folder', done: 'imported' },
  ocr: {
    one: 'Make a scan searchable',
    many: 'Make # scans searchable',
    label: 'OCR',
    note: ['A searchable PDF replaces the scan. The scan goes to the trash.', 'Searchable PDFs replace the scans. The scans go to the trash.'],
    done: 'made searchable',
  },
  ocr_text: {
    one: 'Make a document searchable',
    many: 'Make # documents searchable',
    label: 'OCR',
    note: ['The recognized text goes into its notes file. The document stays as it is.', 'The recognized text goes into their notes files. The documents stay as they are.'],
    done: 'made searchable',
  },
  ocr_none: {
    one: 'Mark a document as having no text',
    many: 'Mark # documents as having no text',
    label: 'OCR',
    note: ['OCR found no text in it.', 'OCR found no text in them.'],
    done: 'marked as having no text',
  },
  unocr: {
    one: 'Undo OCR for a document',
    many: 'Undo OCR for # documents',
    label: 'OCR',
    note: ['The scan comes back from the trash. The searchable PDF goes there instead.', 'The scans come back from the trash. The searchable PDFs go there instead.'],
    done: 'OCR undone',
  },
  unocr_text: { one: 'Undo OCR for a document', many: 'Undo OCR for # documents', label: 'OCR', note: ['OCR is undone.', 'OCR is undone.'], done: 'OCR undone' },
  encrypt: {
    one: 'Encrypt a document',
    many: 'Encrypt # documents',
    label: 'Encryption',
    note: ['The server can no longer read it.', 'The server can no longer read them.'],
    done: 'encrypted',
  },
  decrypt: {
    one: 'Decrypt a document',
    many: 'Decrypt # documents',
    label: 'Encryption',
    note: ['It is stored unencrypted on the server again.', 'They are stored unencrypted on the server again.'],
    done: 'decrypted',
  },
  pair: { one: 'Reconnect a document with its notes file', many: 'Reconnect # documents with their notes files', label: 'Notes file', done: 'reconnected with its notes file' },
  new_id: { one: 'Give a copied document its own ID', many: 'Give # copied documents their own IDs', label: 'ID', note: ['It gets its own ID.', 'Each gets its own ID.'], done: 'given its own ID' },
  accept_edit: {
    one: 'Accept a change made outside chiro',
    many: 'Accept # changes made outside chiro',
    label: 'Outside change',
    note: ['The file stays as it is now.', 'The files stay as they are now.'],
    done: 'outside change accepted',
  },
  name_folder_note: { one: 'Rename a folder note', many: 'Rename # folder notes', label: 'New name', done: 'renamed' },
  create_folder: { one: 'Create a folder', many: 'Create # folders', label: 'In', done: 'created' },
  remove_folder: { one: 'Delete an empty folder', many: 'Delete # empty folders', label: 'In', done: 'deleted' },
  restore_folder: { one: 'Restore a folder', many: 'Restore # folders', label: 'In', done: 'restored' },
  rename_folder: { one: 'Rename a folder', many: 'Rename # folders', label: 'New name', done: 'renamed' },
  renumber_folder: { one: 'Renumber a folder', many: 'Renumber # folders', label: 'New name', done: 'renumbered' },
}

/** The past of each heading's first word. */
const PAST: Record<string, string> = {
  Accept: 'Accepted',
  Change: 'Changed',
  Create: 'Created',
  Decrypt: 'Decrypted',
  Delete: 'Deleted',
  Edit: 'Edited',
  Encrypt: 'Encrypted',
  Give: 'Gave',
  Import: 'Imported',
  Make: 'Made',
  Mark: 'Marked',
  Move: 'Moved',
  Reconnect: 'Reconnected',
  Remove: 'Removed',
  Rename: 'Renamed',
  Renumber: 'Renumbered',
  Restore: 'Restored',
  Start: 'Started',
  Undo: 'Undid',
  Update: 'Updated',
}

type AnyOp = Pick<OpView, 'op' | 'target'>

/** One document or folder and everything the plan does to it. */
export type PlanItem<T> = { ops: T[] }

/** Items the plan does the same to; [kind] is null where each has several changes. */
export type PlanGroup<T> = { kind: string | null; items: PlanItem<T>[] }

/** [ops] by document, and the documents with one and the same change together, each in the plan's order. */
export function groups<T extends AnyOp>(ops: T[]): PlanGroup<T>[] {
  const items: PlanItem<T>[] = []
  const byTarget = new Map<string, PlanItem<T>>()
  for (const op of ops) {
    const known = op.target ? byTarget.get(op.target) : undefined
    if (known) {
      known.ops.push(op)
      continue
    }
    const item = { ops: [op] }
    items.push(item)
    if (op.target) byTarget.set(op.target, item)
  }
  const found = new Map<string | null, PlanGroup<T>>()
  for (const item of items) {
    // A new filing suggestion comes along with OCR: it does not make the change another one.
    const kinds = new Set(item.ops.map((op) => op.op))
    if (kinds.size > 1) kinds.delete('suggest')
    const kind = kinds.size === 1 ? [...kinds][0] : null
    const group = found.get(kind)
    if (group) group.items.push(item)
    else found.set(kind, { kind, items: [item] })
  }
  return [...found.values()]
}

/** "Move 3 documents". */
export function groupTitle(group: PlanGroup<AnyOp>): string {
  const n = group.items.length
  const words = group.kind ? WORDS[group.kind] : undefined
  if (words) return n === 1 ? words.one : words.many.replace('#', String(n))
  return n === 1 ? 'Change a document' : `Change ${n} documents`
}

/** What the whole plan does, in one line. */
export function planTitle(all: PlanGroup<AnyOp>[]): string {
  if (all.length === 1) return groupTitle(all[0])
  const items = all.reduce((n, g) => n + g.items.length, 0)
  const documents = all.every((g) => g.items.every((i) => i.ops[0].target))
  return documents ? `Change ${items} documents` : `Make ${items} changes`
}

/** [title] once the plan is applied: "Moved 3 documents". */
export function past(title: string): string {
  const [verb, ...rest] = title.split(' ')
  return [PAST[verb] ?? verb, ...rest].join(' ')
}

/** What follows from a change of [kind], for [n] documents. */
export function consequence(kind: string, n = 1): string | null {
  return WORDS[kind]?.note?.[n === 1 ? 0 : 1] ?? null
}

export function kindLabel(kind: string): string {
  return WORDS[kind]?.label ?? fieldLabel(kind)
}

/** A key as people read it: `date_source` is "Date source". */
export function fieldLabel(key: string): string {
  const words = key.replace(/_/g, ' ')
  return words.charAt(0).toUpperCase() + words.slice(1)
}

/** The part of a vault path that names the place: from its ID folder on, else the last folder. */
export function shortFolder(path: string): string {
  if (path === '.trash') return 'Trash'
  const parts = path.replace(/\/+$/, '').split('/')
  const id = parts.findIndex((p) => /^\d\d\.\d\d(\s|$)/.test(p))
  return parts.slice(id < 0 ? -1 : id).join('/')
}

/** What was done to an applied plan's document, after its name; [kind] is what the heading says already. */
export function appliedDetail(ops: AppliedOp[], kind: string | null): string {
  return ops
    .filter((op) => op.op !== 'suggest' || ops.length === 1)
    .map((op) => {
      const to = op.to ? `to ${op.op === 'move' ? shortFolder(op.to) : op.to}` : (op.keys ?? []).map((k) => k.replace(/_/g, ' ')).join(', ')
      return kind ? to : [WORDS[op.op]?.done ?? op.op.replace(/_/g, ' '), to].filter(Boolean).join(' ')
    })
    .filter(Boolean)
    .join(' · ')
}
