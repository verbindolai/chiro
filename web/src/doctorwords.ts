import { count, tierName } from './format.ts'
import type { IconName } from './icons.tsx'
import type { DoctorFinding, DoctorKind, DoctorReport } from './types.ts'

/** How the Doctor page says a kind of finding: one sentence, and what it means for you. */
export type Words = {
  /** `fix`: something may be lost or unprotected. `decide`: only you know what is right. */
  group: 'fix' | 'decide'
  icon: IconName
  one: (f: DoctorFinding) => string
  many: (n: number) => string
  line: (f: DoctorFinding) => string
}

/** What a finding is about: the document's title, else the last part of its path. */
export function nameOf(f: DoctorFinding): string {
  return f.title ?? lastPart(f.path).replace(/\.md$/, '')
}

const lastPart = (path: string) => path.split('/').pop() ?? path

/** The name of the folder a path lies in. */
export const folderName = (path: string) => lastPart(path.split('/').slice(0, -1).join('/'))

/** "A, B and C". */
function listed(names: string[]): string {
  return names.length < 2 ? names.join('') : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
}

const name = (what: string, all: string, line: string): Words => ({
  group: 'decide',
  icon: 'edit',
  one: (f) => `${lastPart(f.path)} ${what}`,
  many: (n) => `${n} names ${all}`,
  line: () => line,
})

const WORDS: Record<string, Words> = {
  hash_mismatch: {
    group: 'fix',
    icon: 'alert',
    one: (f) => `${nameOf(f)} may be damaged`,
    many: (n) => `${count(n, 'document', 'documents')} may be damaged`,
    line: (f) =>
      f.damaged
        ? 'The file changed, but nobody edited it. Bring it back from a backup.'
        : 'The file is no longer the one chiro filed. Bring it back from a backup.',
  },
  filing_rule: {
    group: 'decide',
    icon: 'inbox',
    one: (f) => (f.message.startsWith('chiro cannot') ? 'chiro can’t use your filing rules' : 'A filing rule has lost its folder'),
    many: (n) => `${n} filing rules have lost their folder`,
    line: () => 'Put it right under Inbox → Filing rules. Until then, what it could fit is not sent to the cloud classifier.',
  },
  encryption_key: {
    group: 'fix',
    icon: 'lock',
    one: () => 'The encryption settings are not in order',
    many: () => 'The encryption settings are not in order',
    line: () => 'chiro encrypts nothing until this is fixed. The recovery key still opens every file.',
  },
  encrypted_file: {
    group: 'fix',
    icon: 'lock',
    one: (f) => `${nameOf(f)} and its notes don’t agree about encryption`,
    many: (n) => `${count(n, 'document', 'documents')} and their notes don’t agree about encryption`,
    line: () => 'No client and no mirror gets it meanwhile. Bring both files back from a backup.',
  },
  not_encrypted: {
    group: 'fix',
    icon: 'lock',
    one: (f) => `${nameOf(f)} is not encrypted`,
    many: (n) => `${count(n, 'document is', 'documents are')} not encrypted`,
    line: () => 'The tier asks for it. Until then anyone with the vault folder can read the file.',
  },
  orphaned_notes_file: {
    group: 'fix',
    icon: 'file',
    one: (f) => `The file of ${nameOf(f)} is missing`,
    many: (n) => `${count(n, 'file is', 'files are')} missing, only the notes are left`,
    line: () => 'It was moved, renamed or deleted outside chiro. Put it back beside its notes.',
  },
  bad_frontmatter: {
    group: 'fix',
    icon: 'note',
    one: (f) => `chiro can’t read the notes of ${nameOf(f)}`,
    many: (n) => `chiro can’t read ${count(n, 'notes file', 'notes files')}`,
    line: () => 'The block at the top is not valid. Correct it in a text editor.',
  },
  duplicate_content: {
    group: 'decide',
    icon: 'fileText',
    one: (f) => {
      const n = f.copies?.length ?? 2
      return `The same document is filed ${n > 2 ? `${n} times` : 'twice'}`
    },
    many: (n) => `${n} documents are filed more than once`,
    line: (f) =>
      f.copies?.length ? `${nameOf(f)}, in ${listed(f.copies.map((c) => folderName(c.path)))}` : nameOf(f),
  },
  tier_loosening: {
    group: 'decide',
    icon: 'lock',
    one: () => 'A tier setting has no effect',
    many: (n) => `${n} tier settings have no effect`,
    line: (f) =>
      f.tier && f.above
        ? `${nameOf(f)} is set to ${tierName(f.tier)}, but ${f.byRule ? 'a rule makes it' : 'its folder is'} ${tierName(f.above)}. It stays ${tierName(f.above)}.`
        : `${nameOf(f)} is set more open than what is above it allows. The stricter tier counts.`,
  },
  unknown_tier: {
    group: 'decide',
    icon: 'lock',
    one: (f) => `${nameOf(f)} names a tier that doesn’t exist`,
    many: (n) => `${n} settings name a tier that doesn’t exist`,
    line: () => 'Choose one of your tiers instead.',
  },
  flags_missing: {
    group: 'decide',
    icon: 'eye',
    one: (f) => `${nameOf(f)} has hidden content`,
    many: (n) => `${n} PDFs have hidden content`,
    line: () => 'Ignore what is harmless. Mark the rest, and AI clients need your approval to read it.',
  },
  folder_name: {
    group: 'decide',
    icon: 'folder',
    one: (f) => `The folder ${lastPart(f.path)} doesn’t fit where it is`,
    many: (n) => `${n} folders don’t fit where they are`,
    line: () => 'Its number belongs somewhere else, or it has none. Rename or move it.',
  },
  outside_id: {
    group: 'decide',
    icon: 'folder',
    one: (f) => `${nameOf(f)} is not in an ID folder`,
    many: (n) => `${count(n, 'document is', 'documents are')} not in an ID folder`,
    line: () => 'Move it into one, such as 11.01.',
  },
  name_not_nfc: name('is written in an unusual way', 'are written in an unusual way', 'It looks right, but some disks see a different name. Type the name once more.'),
  name_too_long: name('is too long for Windows', 'are too long for Windows', 'Give it a shorter title.'),
  name_forbidden_character: name('has a character Windows or Obsidian can’t take', 'have a character Windows or Obsidian can’t take', 'Rename it without that character.'),
  name_case_collision: name('differs from another only in upper and lower case', 'differ from another only in upper and lower case', 'On Windows and macOS one hides the other. Rename one.'),
  missing_notes_file: {
    group: 'decide',
    icon: 'note',
    one: (f) => `${nameOf(f)} has no notes file`,
    many: (n) => `${count(n, 'document has', 'documents have')} no notes file`,
    line: () => 'chiro usually adds it by itself. If this stays, a document was copied or moved outside chiro.',
  },
  file_mismatch: {
    group: 'decide',
    icon: 'note',
    one: (f) => `The notes of ${nameOf(f)} name another file`,
    many: (n) => `${n} notes files name another file`,
    line: () => 'chiro usually corrects this by itself. If it stays, correct “file” in the notes.',
  },
  duplicate_id: {
    group: 'decide',
    icon: 'note',
    one: (f) => `${nameOf(f)} has the same id as another document`,
    many: (n) => `${n} documents share an id with another one`,
    line: () => 'It was copied together with its notes. chiro usually gives the copy a new id by itself.',
  },
  unexpected_system_file: {
    group: 'decide',
    icon: 'file',
    one: (f) => `${lastPart(f.path)} doesn’t belong in the system folder`,
    many: (n) => `${n} files don’t belong in the system folder`,
    line: () => 'Move it into an ID folder, or delete it.',
  },
  missing_embed: {
    group: 'decide',
    icon: 'note',
    one: (f) => `The notes of ${nameOf(f)} don’t show the document`,
    many: (n) => `${n} notes files don’t show their document`,
    line: () => 'It matters only in Obsidian. Add the line with ![[file name]] again.',
  },
  property_not_obsidian: {
    group: 'decide',
    icon: 'note',
    one: (f) => `Obsidian can’t show a detail of ${nameOf(f)}`,
    many: (n) => `Obsidian can’t show a detail of ${n} documents`,
    line: () => 'Make it a single value or a list of values.',
  },
  schema_violation: {
    group: 'decide',
    icon: 'note',
    one: (f) => `${nameOf(f)} has a detail chiro can’t use`,
    many: (n) => `${n} files have a detail chiro can’t use`,
    line: () => 'A value has the wrong form, such as a date that is not a date.',
  },
  missing_cachedir_tag: {
    group: 'decide',
    icon: 'backup',
    one: () => 'Backup tools would copy chiro’s cache too',
    many: () => 'Backup tools would copy chiro’s cache too',
    line: () => 'chiro corrects this by itself when the server starts.',
  },
  lost_folder_note: {
    group: 'decide',
    icon: 'folder',
    one: (f) => `The settings of ${folderName(f.path)} have an old name`,
    many: (n) => `The settings of ${n} folders have an old name`,
    line: () => 'The folder was renamed outside chiro. Rename the note like the folder, or delete it.',
  },
}

/** The words for [kind]; a kind this page does not know yet speaks for itself. */
export function wordsFor(kind: DoctorKind): Words {
  return (
    WORDS[kind.code] ?? {
      group: 'decide',
      icon: 'info',
      one: (f) => `${kind.label}: ${nameOf(f)}`,
      many: (n) => `${kind.label} (${n})`,
      line: (f) => f.message,
    }
  )
}

const NOTES: Record<string, string> = {
  number_gap: 'Folder numbers that are not used',
  no_frontmatter: 'Notes of your own',
  tier_pinned: 'Folders stricter than the one above them',
  encrypted_outside: 'Encrypted, though their tier doesn’t ask for it',
  schema_violation: 'Trashed documents with a detail chiro can’t use',
}

/** One line for a kind that needs nothing. */
export const noteLine = (kind: DoctorKind) => NOTES[kind.code] ?? kind.label

/** The kinds that ask something of the owner: every problem, and the PDFs one plan can mark. */
export const asks = (kind: DoctorKind) => !kind.notice || kind.code === 'flags_missing'

/** What the check covered: "742 documents checked", and where they are once more than the filed ones count. */
export function covered(report: Pick<DoctorReport, 'documents' | 'filed' | 'inbox' | 'trash'>): { total: string; where: string | null } {
  const { documents, filed = 0, inbox = 0, trash = 0 } = report
  const parts = [`${filed} filed`]
  if (inbox > 0) parts.push(`${inbox} in the inbox`)
  if (trash > 0) parts.push(`${trash} in the trash`)
  const known = filed + inbox + trash
  return { total: `${count(documents, 'document')} checked`, where: known === documents && parts.length > 1 ? listed(parts) : null }
}

/** The page's verdict, in one sentence. */
export function verdict(kinds: DoctorKind[]): { ok: boolean; title: string } {
  const fix = kinds.filter((k) => asks(k) && wordsFor(k).group === 'fix')
  const total = fix.reduce((n, k) => n + k.findings.length, 0)
  if (total === 0) return { ok: true, title: 'Nothing is damaged' }
  const damaged = fix.find((k) => k.code === 'hash_mismatch')?.findings.length ?? 0
  if (damaged === total) return { ok: false, title: `${count(total, 'document')} may be damaged` }
  return { ok: false, title: `${count(total, 'thing')} to fix` }
}
