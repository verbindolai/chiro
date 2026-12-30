# The vault format

A chiro vault is an ordinary folder. Everything that matters is in plain files you can open
without chiro: original documents, Markdown with YAML frontmatter, YAML and JSON Lines. What
chiro knows beyond that is a cache it rebuilds. Text is UTF-8 with LF line endings, and names
are Unicode NFC, so macOS, Linux and Windows agree on them. The machine-readable part is in
[vault-format/schemas/](vault-format/schemas/): JSON Schemas for notes files, folder notes,
`policies.yaml`, `mirrors.yaml`, `clients.yaml`, `encryption.yaml` and `filing.yaml`.

One kind of file is not plain, and only if you turn it on: with encryption on, the documents of
the tiers that allow it (by default only the last) are [age](https://age-encryption.org) files, which
the `age` tool opens with your recovery key and nothing of chiro
([Encrypted documents](#encrypted-documents)).

## Layout

```
<vault>/
├── 00-09 System/
│   ├── 01 Chiro/                    chiro's own files; never shown to clients or mirrored
│   └── 02 Eingang/                  the inbox: documents waiting for review
├── 10-19 Finanzen/                  area
│   ├── 10-19 Finanzen.md            folder note (optional)
│   └── 12 Bank & Depot/             category
│       └── 12.02 Musterbank/        ID
│           ├── 2026-03-31 Musterbank - Kontoauszug März 2026.pdf
│           └── 2026-03-31 Musterbank - Kontoauszug März 2026.pdf.md    notes file
├── .chiro/                          cache, safe to delete
└── .trash/                          deleted documents until they are purged
```

Folders follow [Johnny.Decimal](https://johnnydecimal.com): areas (`10-19 Name`), categories
(`12 Name`) and IDs (`12.02 Name`), recognised by their numbers; the names after the numbers are
free and may be in any language (`02 Inbox` in an English vault). Documents live in ID folders;
plain subfolders inside an ID folder belong to it. Renaming the text after a number is always
safe. [starter-scheme.yaml](vault-format/starter-scheme.yaml) is the structure `chiro init`
creates, in German and English. Its questions (what the vault is for, a business's form and
staff, the country) choose which areas and categories a new vault gets, some of their names, and
the starter rules, such as how long business records are held; the answers are kept nowhere. Each
area keeps its number whatever else is chosen, so a business is always `30-39`.

Files chiro files are named `YYYY-MM-DD Correspondent - Title.ext`, at most 100 characters
before the extension, without the characters Windows or Obsidian links cannot take. A title
that starts with the same date or ends in the same extension does not repeat them in the name. A name
you give a file yourself is respected, and a new title alone does not rename a filed document.

## Notes files

Every document has a notes file beside it, its file name plus `.md`: an ordinary Obsidian note
whose frontmatter holds the metadata and whose body embeds the document.

```markdown
---
chiro: 0
id: 01JDX4Q8M3K7R2B6YQ9T0C5W1E
file: "2026-03-31 Musterbank - Kontoauszug März 2026.pdf"
sha256: 9f2c4e0b1d7a6c3e8f5a2b9d0c4e7f1a3b6d9e2c5f8a1b4d7e0c3f6a9b2d5e8f
title: Kontoauszug März 2026
date: 2026-03-31
date_source: document
correspondent: Musterbank
type: bank-statement
tags: [finanzen/bank, steuer/2026]
added: 2026-04-02T09:14:00+02:00
source: scanner
---
![[2026-03-31 Musterbank - Kontoauszug März 2026.pdf]]

## Notes
Your own notes. chiro never edits this section.
```

- `id` is the document's identity for life: it survives renames and moves, and the `sha256`
  lets chiro find a document again after a move outside chiro.
- chiro owns the keys it defines and the `## Extracted text` section (OCR text of images). You
  own `## Notes`, every other section and every other key; chiro keeps unknown keys and their
  order.
- What chiro writes there of a scan or a file's name is a stranger's words, and a note
  program acts on what a note holds. So the text under `## Extracted text` is written so that no
  part of it is Markdown: a backslash stands before what would start a link, a picture, a tag, a
  heading, code, a formula or a comment (`\[`, `\<`, `\#`), and the program shows the characters
  without fetching or running anything. And no value chiro sets in the head of a notes file
  beside a file holds `<%`, whether chiro made it (a title made of the file's name, a sender
  read from a letterhead, the `suggested_*` keys, `imported_from`), a client proposed it or you
  typed it: chiro writes a blank between the two characters, so that a template plugin finds no
  command there. A file that comes in through chiro (an upload, a client) gets such a name
  too. `file` names the file as it is on disk, so a file you put into the vault yourself
  keeps the name you gave it, there and in the embed. A Markdown document's own head and text
  are its author's, and are written as given, except what an AI client writes: a document it
  added to the inbox, and a note it creates or edits with a plan (you approve the text, but the
  plan does not show what a plugin would do with it). A client can be talked into writing
  anything by what it reads. Its head holds no `<%` either, and no key that is not a plain word (letters,
  digits, blanks, `_`, `-`, `.`). Its text, a new note's heading included, keeps headings, bold,
  italics, strikethrough, lists, task boxes, quotes, tables, rules, and links to a web page or a
  mail address (`[text](https://…)`, `[text](mailto:…)`); everything else that starts markup gets
  a backslash, as in `## Extracted text`: code of every kind (so no plugin finds a block or a query
  to run), HTML, pictures and other embeds, links into the vault, tags, formulas, comments and
  fields. A backslash the text already has before a sign stays the escape it is, so a text written
  this way reads the same when it is written again. A client's edit sends a note's whole new text,
  or the whole `## Notes` of a document, and all of it is written this way: your own links, tags
  and code in that note show as characters after a client edits it. A Markdown document's title is
  its own `title`, else its first `# Heading` as it reads, without Markdown's backslashes. Text an
  older chiro wrote stays as it was written.
- A Markdown document carries the same frontmatter itself, instead of a notes file beside it.
- In the inbox, `suggested_*` keys hold chiro's suggestion of where the document belongs.
  `suggested_by` names the cloud classifier when it chose the folder, or the client that added the
  document when it did. Without a `suggested_path` it says that the classifier chose a sealed area or
  category in which chiro found no fitting ID folder. What the classifier
  answered beside the folder is in `suggested_classifier_type`, `_title`, `_correspondent` and
  `_tags` (the tags it added), whether chiro took it or not; where it took the rules' place, the
  rules' value is in `suggested_rules_type`, `_title` or `_correspondent`. What an AI client gave
  with a document it added is in `suggested_client_path`, `_title`, `_date`, `_correspondent`,
  `_type` and `_tags`, whether chiro took it or not. It comes before the classifier's and the
  rules', whose folder is then in `suggested_rules_path`. Where one of your own filing rules
  decided a field, its name is in `suggested_by_rule_path`, `_type`, `_correspondent` or `_tags`,
  and what it replaced in the `suggested_rules_*` keys: those are chiro's own suggestion, not your
  rules'. Filing clears them all.
- `source` says how a document came in: `upload`, `import`, `scanner`, `cli`, `external` (put
  into the vault outside chiro), `mirror:<name>` from a mirror's inbox, or `client:<id>` from an
  AI client, for a document it added to the inbox or a note it proposed.
- `flags` (`hidden_text`, `javascript`, `injection_suspect`) are set by chiro's checks of what a
  PDF hides from a reader; only you take one out. `injection_cleared`, `hidden_text_cleared` and
  `javascript_cleared` hold the SHA-256 of the file you decided is harmless: while it matches, no
  check asks for the flag.

## Folder notes and tiers

Any area, category or ID folder may have a folder note named after it (`10-19 Finanzen.md`). Its
frontmatter sets what everything below inherits: `tier`, `trash_retention_days`, `hold`,
`backup: exclude`, `ocr: off`, `search: metadata` (found by metadata only, not by its text) and
`injection: patterns`. Its body is yours.

A tier says what a document releases to a local and to a cloud client: the full text, redacted
text, either only after your approval, or nothing. The default tiers, from most open, are `open`,
`redacted`, `ask` and `sealed`; `policies.yaml` defines them and can rename or add tiers. A
document's tier is the most restrictive of its folders' tiers, the rules in `policies.yaml` that
match it, and its own `tier`; a setting below can tighten a tier, never loosen it. The last tier
is never released to a client and never in a folder mirror.

`encryption` on a tier says whether its documents are encrypted while encryption is on: `allow` or
`none`. Without the key, the last tier allows it and every other tier does not. It turns nothing on
by itself: that takes `encryption.yaml`, described next.

`offline` on a tier says whether your own devices may keep its documents for use without a
connection: `allow` or `none`. Without the key, every tier but the last allows it. An encrypted
document goes by the tier it is filed in, and stays encrypted on the device.

## Encrypted documents

Off unless you turn it on in the web app, on the **Encryption** page. A vault without
`00-09 System/01 Chiro/encryption.yaml` has no encrypted file, and everything on this page but
this section describes it.

With it on, a document in a tier that allows encryption (below: an encrypted tier; the last tier,
unless `policies.yaml` says otherwise) is an age file: its own name plus `.age`, encrypted to the
public key in `encryption.yaml`. The private key is never on the server: it is your recovery key
(24 words, and the same key as an `AGE-SECRET-KEY-1…` line), and each passkey you let unlock holds
it wrapped. So chiro can encrypt a document and cannot read one again.

```
41.02 Hausarztpraxis/
├── 2026-06-03 Dr. med. Sabine Roth - Arztbrief Blutbild.pdf.age
└── 2026-06-03 Dr. med. Sabine Roth - Arztbrief Blutbild.pdf.age.md    notes file, not encrypted
```

```yaml
file: "2026-06-03 Dr. med. Sabine Roth - Arztbrief Blutbild.pdf.age"
sha256: 4be0…      # of the age file, as it is on disk
encrypted: age
plain_sha256: 7c1d…   # of the document before it was encrypted
```

- **Without chiro**: `age -d -i chiro-recovery-key.txt -o letter.pdf "… .pdf.age"`. The file
  the web app lets you download when you turn encryption on is an age identity file as it is.
- **What stays readable**: the file's name, its folders, and its notes file with the title, date,
  sender, tags and your `## Notes`. chiro lists and finds the document by them. Its
  `## Extracted text` is removed when the document is encrypted, as is everything `.chiro/` held of
  its text and pages.
- **`plain_sha256`** is how chiro checks a decrypted file before it takes it back, and how it knows
  the document when the same file comes in again. Someone who has a file can thereby tell that
  it is in the vault.
- **A Markdown document** in an encrypted tier becomes `Name.md.age` with a notes file
  `Name.md.age.md` that carries its frontmatter; decrypted, it is one file again.
- **Only chiro's plans encrypt and decrypt.** A plan that takes a document into an encrypted tier
  encrypts it in the same step; one of yours that takes it out decrypts it, in your browser,
  with your key. An encrypted document counts as the last tier wherever it lies, also in a more
  open tier that allows encryption: no client and no mirror gets anything of it. An
  age file that chiro did not make (no `encrypted: age` in its notes file) is a document like any
  other.
- **The trash follows.** A document trashed from an encrypted tier is encrypted where it lies, in
  `.trash/<date>_<id>/`, and so is the earlier file of a document there: the scan that OCR
  replaced holds the same pages, so it is encrypted and decrypted with its document.
- **The logs hold no text of an encrypted document.** `undo/` keeps each plan's operations to
  reverse them. When a document is encrypted, every record that carries its text (a note's body,
  what OCR read from an image) is rewritten without it, the encrypting plan's own and earlier
  ones; a record that lost the step which would write earlier text back says so
  (`redacted: true`). `audit/released/` keeps what a client was given redacted: the texts of
  requests that named the document are deleted, the records stay, and one more
  (`tool: encryption`, `decision: text removed`) says how many went.
- **`encryption.yaml`** holds the public key (`recipient`), `prf_salt`, and under `passkeys` one
  entry per passkey that unlocks: its credential id, the host it belongs to (`rp`), and the private
  key encrypted with AES-256-GCM under a key that only that passkey gives (the WebAuthn PRF
  extension, through HKDF-SHA-256). Nothing in the file is secret, and it travels with the vault:
  a restored or moved vault opens with the recovery key, and with a passkey when the server has the
  same host name. Because the file lies where anything with the vault folder can write, chiro
  notes the public key outside the vault (`encryption-key` in its data folder) when you turn
  encryption on, and encrypts nothing while the file names another key, is gone or cannot be read.

## chiro's own files

```
00-09 System/01 Chiro/
├── policies.yaml          tiers, rules, trash and limits
├── mirrors.yaml           sync targets and their limits
├── clients.yaml           AI clients and chats, their trust and limits (tokens only as SHA-256)
├── encryption.yaml        only with encryption on: the public key, and who unlocks
├── filing.yaml            your filing rules, once you make one
├── backup.ignore          what backups leave out, in gitignore syntax
├── journal/2026-11.jsonl  every change to the vault, in order
├── undo/2026-11.jsonl     applied plans and how to reverse them
├── results/2026-11.jsonl  how good the inbox suggestions were, in numbers
└── audit/2026-11.jsonl    every client request and every decision
```

The logs are JSON Lines, append-only, one file per month. This folder holds what the archive
needs to be the same archive on another server. Secrets are never in the vault: the known-secrets
list, its key and backup passwords live in chiro's data folder or the server's environment
([configuration.md](configuration.md#what-chiro-keeps-for-itself)), and client tokens are kept only
as their SHA-256.

`results/` gets one record for each document you file from the inbox, so that the suggestions can be
measured and improved. chiro sends it nowhere: no AI client, chat, model or mirror gets it. A record
holds numbers, never a title, a file name, a correspondent, a tag, a folder's name or any text:

- `doc`, the document's id, and `ts`, when you filed it. A document filed again after an undo has a
  second record; the last one counts.
- `source`, how it came in (as in its notes, without a client's id or a mirror's name), and `text`,
  whether chiro had text to read or only a file name.
- `folder`, the number of the folder you chose, and `existed`, whether that folder was there when the
  suggestion was made.
- `builtin` for chiro's own logic and `classifier` for the cloud classifier, each by itself, also
  where one took the other's place: the number of the suggested `folder`, `new_folder`, `similarity`
  to the nearest filed document, the `logic` that chose the folder, or the `model`, and for a sealed
  area or category the classifier answered, its number in `within`. `folder_right`,
  `category_right`, `type_right`, `correspondent_right`, `title_right`, `date_right` and
  `tags_right` (every suggested tag was kept) say whether you kept it; one that is missing was not
  suggested.
- `rule`, the same for what your [filing rules](#filing-rules) filled in, without saying which rule it
  was. Of the tags only those count that no other source suggested too.
- `version`, the chiro that made the suggestion.

A document that was in the inbox before chiro kept these suggestions has a record without them.

`results/archive-tests.jsonl` gets one record for each test on the archive: `ts`, the `version` tested,
how many `documents` were tried, for how many the folder (`right`) and the category (`category_right`)
were right, how many were `left_out`, and the same by the `logic` that chose the folder. The web app
shows and deletes all of `results/`; you may also delete the files yourself.

`.chiro/` is a cache (the search index, embeddings, extracted text, fingerprints, and what was
suggested for documents in the inbox): delete it and chiro builds it again, except the suggestions,
which only the next `results/` records miss. Deleting never removes a file: a document and its notes file move to
`.trash/<date>_<id>/` with where they came from, and are purged after the retention days.

`chiro doctor` checks a vault against this format and the schemas, and says what to fix.

## Filing rules

`filing.yaml` holds your rules for new documents, checked from top to bottom:

```yaml
chiro: 0
rules:
- name: Allbund letters
  when:
  - in: head
    any: [Allbund, Allbund Krankenkasse]
  unless:
  - in: text
    any: [Gehaltsabrechnung]
  set:
    folder: '41.01'
    correspondent: Allbund Krankenkasse
    tags: ['steuer/{year}']
```

- A rule fits when every condition under `when` does and none under `unless`. Of the words in
  `any`, one is enough. They are found as whole words, in capitals or not.
- `in` says where to look: `head` is the file name and the letterhead (the first ten lines), `text`
  the file name and the whole text, `added_by` who added the document (`you`, `client:<id>` or
  `mirror:<name>`).
- `set` fills in `folder` (an ID folder's number, so that a new name changes nothing), `type`,
  `correspondent` and `tags`; `{year}` in a tag is the year of the document's date. For each field
  the first rule that fits and sets it decides, and tags add up. What no rule sets is chiro's to
  suggest.
- Rules run on the server, before chiro's own suggestion counts and before anything goes to the
  cloud classifier, and again once OCR has read a scan. Neither the classifier nor a client changes
  a field a rule decided. A document that a rule puts into a folder closed to cloud clients is not
  sent to the classifier, nor is one that fits a rule whose folder is gone, nor any while chiro
  cannot read the file.
- A rule only suggests: you still file the document. No client sees the rules or can change them.

`id` tells rules apart in the web app, which gives one to each. It writes the file anew when you
change a rule there, so comments and keys of your own in it are lost then.

## A vault, an empty folder, or neither

chiro asks this of every folder it is pointed at: the server's `CHIRO_VAULT`, and the `VAULT` of
each command.

- **A vault** has `00-09 <name>/01 <name>/policies.yaml`, whatever the text after the numbers.
  Nothing else marks it: a vault without `.chiro/` is still a vault, and chiro builds the cache
  again.
- **An empty folder** is missing, empty, or holds nothing but `.chiro/`, `lost+found` (a new file
  system has one at its root; chiro leaves it out of the vault) and the files an operating system
  writes into folders by itself: `.DS_Store`, `._*`, `.localized`, `Thumbs.db`, `desktop.ini`. A
  new vault may be made in it, by `chiro init`, `chiro import` or the first setup in the browser.
- **Any other folder is no vault, and chiro writes nothing into it**: no `.chiro/`, no notes
  files, no folder notes, no index. The server starts but serves no vault, and says why in its log
  and on the web app's first page. Every command refuses it with exit code 2, except `chiro
  doctor`, which only reads and can check a folder before you import it. Its files come into a
  vault through `chiro import` or the setup's import, which only read the folder they import from.

A vault that stops being one while chiro runs (its `policies.yaml` deleted, or files put into an
empty folder before the setup made a vault there) is refused the same way from its next sync on.
