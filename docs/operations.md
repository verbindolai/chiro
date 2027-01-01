# Running chiro

The details of running chiro, for whoever looks after the server, after [install.md](install.md).
How to use the web app is in the [user guide](https://verbindolai.github.io/chiro-docs/), and every
setting in [configuration.md](configuration.md).

- [Memory](#memory)
- [Passkeys and the web app](#passkeys-and-the-web-app): two instances, sharing from a phone, other
  files, importing from another computer
- [AI clients (MCP)](#ai-clients-mcp) and [what they add to the inbox](#adding-to-the-inbox)
- [Approvals and pushes](#approvals-and-pushes)
- [Semantic search](#semantic-search-ollama), [redaction and AI providers](#redaction), [OCR](#ocr)
- [Keys and passwords](#keys-and-passwords), [encryption](#encryption)
- [Backups](#backups), [the doctor](#the-doctor), [offline access](#offline-access),
  [mirrors](#mirrors)
- [Trying chiro on the sample vault](#trying-chiro-on-the-sample-vault)

The `chiro` command runs inside the container, next to the vault (`/vault`). The examples use
Compose, run in the folder of `compose.yaml`; with `docker run`, write `docker exec -it chiro` for
`docker compose exec chiro` and `docker logs chiro` for `docker compose logs chiro`.

```bash
docker compose exec chiro chiro doctor /vault
```

`<server>` is your server's name or address, and `https://<server>:8443` stands for chiro's https
address (`CHIRO_PUBLIC_URL`).

## Memory

chiro and each companion have a hard memory cap, so that a process that runs out of memory cannot
stall the whole server: `CHIRO_MEMORY` for chiro (`2g`), `CHIRO_OLLAMA_MEMORY` for Ollama (`2g`), and
`mem_limit` in `docker/compose.yaml` for the PII service (2 GB). chiro's JVM takes half of its cap as
heap (`CHIRO_SERVER_OPTS`); OCR and `chiro …` commands in the container share the rest. A one-off
`docker run` of the image (an import, a doctor check, an eval) needs its own cap: add `-m 1500m`.

## Passkeys and the web app

The web app is at chiro's https address. It has one owner, who signs in with a passkey; there are no
passwords. A new instance makes the first passkey with its setup link
([install.md](install.md#5-first-setup-in-the-browser)). For a vault made in the shell, make a link
in the container and open it, within ten minutes, in the browser that should hold the passkey:

```bash
docker compose exec chiro chiro passkeys enroll /vault --name "Laptop"
```

From then on, the app's Passkeys page adds passkeys on further devices, lists them and the
signed-in sessions, and removes them; a session lasts at most 7 days, and ends after 1 day without
use. A new passkey, on this device or by a link for another, takes the touch of one you have: a
signed-in browser alone adds none, so a stolen session cannot make itself a way back in. Every
new passkey sends a push, the one from the shell's link too. To recover (a lost phone, no passkey
left):

```bash
docker compose exec chiro chiro passkeys list /vault
docker compose exec chiro chiro passkeys remove /vault <id>   # and signs its sessions out
docker compose exec chiro chiro passkeys sign-out /vault      # every browser
```

Several instances on one server name each keep their own passkeys: a browser offers only the ones
of the instance it is on. They do share the name the passkeys belong to, which matters for
[encryption](#encryption): give an instance that encrypts a host name of its own.

### Two instances on one phone

Two instances install as two apps with the same name and icon. Set `CHIRO_APP_NAME` on one of them,
for example to `chiro-test`, and run `docker compose up -d`: its app is then called that and has an
orange icon with a ring.

Give each vault a name as well, under **Names** on the Server page: it stands in the navigation, in the
browser's tab and before the title of every push.

An app installed before that keeps its old name and icon at first. Chrome on Android notices the
change after you open the app and offers it in the app's menu as **Review app update**. Removing the
app from the device and installing it again always works, and is the way on iPhone and iPad.

### Sharing to chiro from another app

On Android, chiro installed from Chrome (**Install app** in Chrome's menu; a mere shortcut does not
count) appears in the system's share menu. Share PDFs or images to it from any app. chiro opens on
**Shared with chiro**, where **Add to the inbox** uploads them with the same checks as **Add files**,
and **Discard all** or a file's **×** drops them.

- Shared files wait in this browser, not on the server, until you add or discard them, also through a
  sign-in. Any web page could send files to chiro's share address, so nothing goes into the inbox
  without your tap.
- At most 50 files of up to 200 MB each wait at once. They are stored unencrypted, except on a device
  with [offline access](#offline-access).
- A share that came before the service worker was there (the first start, or after the browser's data
  was cleared) is not kept, and the page says so: share the files again.
- A chiro installed before it had this appears in the share menu once Chrome has updated the app.
  Removing chiro from the home screen and installing it again is quicker.

Safari on iPhone and iPad has no share target for web apps. There, use **Add files** or **Photo** on
the Inbox page.

### Photographing paper

**Photo** on the Inbox page opens the camera. After each picture you can photograph the next page, move
a page, turn it or drop it, and **Add to the inbox** makes one PDF of them, which gets OCR like any scan.
**Cut out** takes the paper off the table: drag the four corners onto the paper's, and chiro cuts it out and
pulls it straight. A single photo you leave as it is goes in as an image.

All of this happens in the browser. The photos themselves are not kept, only the PDF. Pages you have
not added yet are lost when chiro is closed or reloaded. For many pages, or for finding the edges by itself, use a
scanner app and [share its PDF to chiro](#sharing-to-chiro-from-another-app).

### Files chiro cannot read

**Add files** takes any file with an ending, up to 200 MiB: a spreadsheet, an archive, another app's
export. Only programs, scripts, Obsidian canvases and temporary files stay out. chiro finds such a
file by its title and notes and gives it back as a download, but cannot look into it:

- No check has read it, so chiro does not notice passwords or bank details in it. The tier of the
  folder you choose protects it.
- The inbox suggests a folder from its name alone. **Accept all** leaves it out until you have
  changed something in its form.
- Filed into an encrypted tier it is encrypted, as any document. A file that was encrypted before,
  such as `backup.age`, becomes `backup.age.age` on disk; unlocking it gives back the `backup.age` you
  added.

### Importing from another computer

The web app's Import page takes a folder dragged into the browser. The chiro CLI does the same from
the command line of any computer that reaches chiro. It is built from this repository, with a JDK 25
(`./gradlew :cli:installDist`, then `cli/build/install/chiro/bin/chiro`):

```bash
chiro import ~/Documents/Archive --server https://<server>:8443 --dry-run
chiro import ~/Documents/Archive --server https://<server>:8443 --map mapping.yaml
```

It prints a code and the address of the page to type it into (`/connect` in the web app). That gives
this one run an import key for 12 hours, which opens imports and nothing else; the page also lists the
keys and revokes them. The folder is only read: its files are hashed, uploaded in pieces (a run that
broke off resumes where it stopped) and wait in chiro's data folder until the plans the import
proposes are applied, rejected or expired. Review and apply them
in the web app's Plans. The mapping file is described in [cli.md](cli.md#moving-an-existing-johnnydecimal-folder-in).

## AI clients (MCP)

chiro answers MCP at `/mcp` on its usual port (the 2026-07-28 protocol and, for older clients,
2025-11-25). Its clients are in `00-09 System/01 Chiro/clients.yaml`, each with its own token. A new
client sees Open documents only, until you raise its limit. Without the PII service, chiro serves a
cloud client Open documents only, whatever its limit says. Every request is in `01 Chiro/audit/`.

The web app's Setup page (and Clients) makes a client and fills its token into ready configs, once.
Or make one in the container; its token is printed once and only its SHA-256 is kept, so copy it
straight into the client:

```bash
docker compose exec chiro chiro clients add /vault --name "Claude Code (Laptop)"
```

**Claude Code**, with the token where it says `<token>`:

```bash
claude mcp add --transport http chiro https://<server>:8443/mcp --header "Authorization: Bearer <token>"
```

**Claude Desktop** runs MCP servers as local programs, so it reaches chiro through
[`mcp-remote`](https://www.npmjs.com/package/mcp-remote). Quit Desktop, add this to the top level
of `claude_desktop_config.json` (Settings → Developer → Edit Config), with your token after
`Bearer `, and start Desktop again:

```json
"mcpServers": {
  "chiro": {
    "command": "npx",
    "args": ["-y", "mcp-remote", "https://<server>:8443/mcp", "--header", "Authorization:${CHIRO_AUTH}"],
    "env": { "CHIRO_AUTH": "Bearer <token>" }
  }
}
```

On plain http (`http://<server>:8090/mcp`, which needs [`CHIRO_WEB_BIND`](configuration.md#compose-only)) add `"--allow-http"` to the arguments; the token then
crosses the network in clear text, so prefer the https address. On a Mac, Desktop asks whether it
may use the local network; without it, its log shows `EHOSTUNREACH`.

A client proposes changes (metadata, moves, notes, trash) only once you let it:
`chiro clients writes /vault <id> approve`. Its plans wait for you under Plans;
it never applies one. The text of a note it creates or edits keeps simple formatting only, like a
text it [adds to the inbox](#adding-to-the-inbox). An edit sends the note's whole new text, so your
own links, tags and code in that note show as plain characters too once you apply it.
`chiro clients list /vault`
shows the clients, `chiro clients revoke /vault <id>` stops a token with its next request,
`chiro clients delete /vault <id>` takes a revoked client off the list for good (the audit log keeps
its requests, but old plans no longer show its name), and
`chiro clients limit /vault <id> <tier> --yes` raises a limit.

### Adding to the inbox

A client adds documents to the inbox once you set **May add to the inbox** on its card in
**Clients** (`add_to_inbox: true` in `clients.yaml`). It is off for a new client, and independent
of whether the client may propose plans. The client then has the tool `add_to_inbox`, in two forms:

- **Text**: a title and Markdown, up to about 1 MB.
- **File**: chiro answers with a one-time upload link and the command that sends the file, such as
  `curl --fail-with-body -T invoice.pdf "https://<server>:8443/upload/<key>"`. The client has to run
  that command on a machine that holds the file and reaches chiro. A link takes one file, works for
  10 minutes, and accepts PDFs, images, `.txt` and `.md`, up to 200 MiB.

The client may also give a title, folder, date, correspondent, type and tags. The inbox suggests these
before what the rules and the classifier found, and names the client beside them. The folder must be
an existing ID folder the client may see. A type or correspondent that would give the document a
looser tier or a shorter hold is only offered beside the field.

A document gets the same checks as an upload in the web app, and its notes say `source: client:<id>`.
A file chiro has already is refused, and a client adds at most 20 documents a day. Every add and
every refusal is on the client's activity in **Clients**. With pushes on, you get one notice for what
came in within two minutes.

**The upload link** is the one route outside your sign-in that takes a file. Its key (256 random
bits, kept only as a hash) is its only protection; it is bound to its client and left out of the
request log. Its address comes from `CHIRO_PUBLIC_URL`, or else from the address the client reached
chiro at. Revoking the client or turning its switch off ends its open links. chiro never fetches a
URL a client names.

**What stays of a client's Markdown.** Obsidian fetches pictures a note embeds, and its plugins run
code where they find it. So chiro keeps headings, bold, italics, strikethrough, lists, task boxes,
quotes, tables, rules, and links to a web page or a mail address. Everything else that starts markup
gets a backslash and shows as the characters it is. [The vault format](vault-format.md#notes-files) has
the exact rule.

## Approvals and pushes

Documents at Ask, flagged documents and a client past the bulk brake wait for your approval.
The approval page is `/approvals/<id>` on chiro's own port; a
push's link opens that one request, and the web app opens all of them on its Approvals page.

Several documents one client asks for stand there in one card, each with a tick and its text to look
at: Approve and Deny count for those that are ticked, and the others go on waiting. A document that is
asked for while you look at the card is marked New and is not ticked. A document in quarantine and
values in clear are always decided on their own.

**Approve this client for an hour** covers more than what is ticked: for that hour the client reads
every document its tier limit allows without asking. Documents in quarantine still ask, and what you
denied stays denied. While it runs, the page shows the client and until when, with **End now**: its
next read that needs your approval asks again, and what it had already asked for waits for you once
more. Both are in the audit log.

**Pushes to the web app** need no other app and no other service on your server. Open chiro in the
browser or the installed app that should get them, and choose **Turn on** on the Overview, or **Turn on in
this browser** under **Pushes** on the Server page. chiro asks for a passkey, since a push's link decides its request
without a sign-in. Do this once on each device.

- On an iPhone or iPad, add chiro to the home screen first and turn pushes on in that app.
- They arrive while chiro is closed, and while the phone cannot reach chiro. To open or approve
  something, it has to reach chiro again (Tailscale on, for example).
- chiro hands each push to the browser maker's push service: Google's for Chrome, Mozilla's, Apple's or
  Microsoft's. The server needs the internet for that. The text is encrypted for your browser; the
  service sees when a push goes to which device, and from which address. No push names a document.
- The list shows every browser that gets pushes, with a test and **Remove**. Pushes also end when you
  remove the passkey that turned them on, but not when a session ends or is signed out.
- When the browser stops taking them (chiro was uninstalled, its data was cleared), the list says so.
  Turn them on there again.

**Before the trash is purged**, about a day ahead, one push says how many documents the next daily purge
deletes for good, and when. It opens the Trash page, where you can restore them. Documents on hold are
not purged and not counted. If chiro was off for more than a day, its first purge can come without a push.

From the shell, a test goes to every browser with pushes on:

```bash
docker compose exec chiro chiro approvals test-push
```

List, approve or deny in the container (the web app's Approvals page does the same):

```bash
docker compose exec chiro chiro approvals list /vault
docker compose exec chiro chiro approvals approve /vault <id> [--hour]
```

**Values in clear** are off by default. To let a
client ask for single redacted values, set `reveal: approve` on a tier in `policies.yaml` (the web
app's Policies page). A cloud client at that tier gets placeholders such as `<IBAN_1>` and calls
the tool `reveal` for the ones it wants; the push and the page show exactly those values, and once
you approve, the same call returns them once. `bulk_brake.reveals` caps the requests per client and
hour.

## Semantic search (Ollama)

With `CHIRO_OLLAMA_URL` set (or the `ollama` profile), chiro embeds every document and merges full
text and vectors. It gets its model (`CHIRO_EMBED_MODEL`,
`embeddinggemma` by default) into Ollama by itself; search uses words alone meanwhile, and
`/api/status` shows the download to a browser signed in to chiro. Ollama has no sign-in, so publish no port for it on your network:
chiro reaches it on a Docker network by its name.

Ollama unloads a model after a few idle minutes, so the first search after a pause waits a few
seconds. To keep it loaded, set `search_model: keep` in the vault's Policies settings;
it then holds about 1 GB of memory. Several
instances can share one Ollama: the model stays loaded while any of them says `keep`.

[cli.md](cli.md) shows how to measure embedding models against an Ollama.

## Redaction

### The cloud classifier

Filing suggestions can be reviewed by a model: Claude Haiku at Anthropic's API unless you choose
another. It is off until you turn it on under Clients, in its entry, where you also choose another
provider and model. It needs the provider's key, set on the AI providers page. Put your own names into
the [known-secrets list](#known-secrets) first. `chiro import --no-cloud` and
`chiro inbox --intake --no-cloud` keep one run local.

Every call is in `01 Chiro/audit/`. What it sent and what came back stay in `.chiro/sent/` for 30 days
(`keep_sent` in its entry in `clients.yaml`; 0 keeps nothing) and unfold under its activity in Clients.

New inbox documents are reviewed in the background, up to 20 in one call, a scan once OCR has read it.
When the provider cannot be reached or is busy, chiro tries again after 1, 5, 15 and 60 minutes, and
then keeps its own suggestion.

Besides the folder, the classifier suggests a type and up to three tags, each only from a list chiro
sends: the types chiro's rules know and those your documents use, and your 200 most used tags. The
lists come from documents a cloud client may see, never from Sealed. With `excerpt` on (the default)
it also suggests a title and a correspondent. Anything outside the lists, or holding a placeholder
such as `<NAME>`, is dropped.

Of a sealed area or category the classifier sees only the name. When it answers one, chiro picks the
folder inside it on your server: the one that holds the sender's mail or is named after the sender,
else the one with the most similar documents. When nothing there is similar, or two folders fit equally
well, the inbox suggests no folder and you choose it.

You accept or fix the suggestions in the inbox, which says where each came from. Type and
correspondent can decide a document's tier, so the classifier's replace chiro's only when that
gives no looser tier and no shorter hold. Whatever an excerpt says to the model, it cannot make a
document more open. What one of your own [filing rules](vault-format.md#filing-rules) (Inbox → Filing rules)
filled in stays, and a document a rule puts into a folder closed to cloud clients is not sent at all.

### AI providers

A provider is an API chiro calls itself. Anthropic's API is built in. On the AI providers page you
add others: anything that speaks the OpenAI chat-completions API (OpenAI, OpenRouter, Mistral, Groq,
Ollama, LM Studio), or an Anthropic API at another address.

- **Address.** For an OpenAI-compatible API, up to and including its version:
  `https://openrouter.ai/api/v1`, or `http://ollama:11434/v1` for the `ollama` companion. chiro calls
  only the addresses you enter here and follows no redirect. The companion holds only the model for
  search until you pull another (`docker compose exec ollama ollama pull <model>`), which needs more
  memory than its default cap (`CHIRO_OLLAMA_MEMORY`).
- **Key.** Set on the provider's card, or in the environment as `CHIRO_AI_<ID>_KEY`
  ([Keys and passwords](#keys-and-passwords)). Pointing a provider at another address clears the key
  set for it here. A server that asks for no key needs none.
- **Trust.** `cloud`, unless you say `local` for a model on your own machines. chiro cannot check
  which it is; it warns when a local provider's address does not look like your own network.
- **Monthly budget.** Optional, in tokens, for every call chiro makes to the provider in a calendar
  month of the server's time zone: what goes in and what comes out, the classifier's and the chats'
  together. Once it is used up, no new call starts until the next month or until you raise it. A call
  that has begun is not cut off, so a month can end a little above its budget.
- **Prices.** Optional, in US dollars for a million tokens in and out. chiro has no price list of its
  own; with yours it shows an estimate, which never stops a call.

The counts are what the provider says each call used, kept in `/data/ai-usage.json` for twelve
months. "Check it answers" asks the provider for its list of models and sends only the key.

The classifier asks its model for JSON by a schema, or for a JSON object with the schema in the prompt
where a provider does not take one. A provider that takes neither fails the call, and the files keep
the rules' suggestions.

### Chats

A chat is a model at one of your AI providers that chiro asks for you, from the web app. The
[user guide](https://verbindolai.github.io/chiro-docs/search#chat) shows how to set one up and use it.
It is a client like the ones that connect: an entry in `clients.yaml` (`kind: chat`) with a tier limit,
and its model reads the vault only through the tools an MCP client has, behind the same gate. It has
no token, so nothing connects with it.

- **Model.** It has to support tool calls: chiro's tools are its only way to the archive.
- **Trust.** A chat is as local as its provider. Set a provider back to `cloud` and its chats are
  cloud clients at once; make it `local` and chiro asks first, because its chats then get in clear
  what a cloud model gets redacted.
- **Sources.** The documents listed under an answer come from the gate's own record, not from the
  model's words.
- **Attaching** a document or folder ("Ask in chat", or "+" beside the field; up to eight per question)
  releases nothing. The model learns the id or folder number and reads it through the gate. Of
  something above the chat's limit it learns only that something is attached that it may not see.
- **Approvals** stand in the conversation and on Approvals; an answer in either place counts. Approve
  gives the model the text for this one answer. Not now, or no answer within ten minutes, lets it go on
  without the document and leaves the request on Approvals. The model never applies a plan it proposed.
- **What leaves.** Your questions, the answers of the tools the model called, and its own earlier
  answers go to the provider with each call. Every call is in `01 Chiro/audit/`; what it sent and what
  came back stay in `.chiro/sent/` for 30 days (`keep_sent`; 0 keeps nothing).
- **Conversations** lie in chiro's data folder (`/data/chat/`), so no client, mirror or backup gets
  them. They hold document text, so they are kept for 7 days after their last message unless you set
  another time (0 keeps them until you remove them). When a chat gets another provider, or its
  provider another trust, the conversation ends and a new one begins.
- **When the model does not answer**, the conversation shows the HTTP status and the provider's own
  message, shortened and without your key. chiro's log has the same line. Your question stays, so you
  can ask again.

### Known secrets

Your own and your family's names, address, IBANs and ID numbers, redacted before anything leaves
the server. The list lies in chiro's data folder (`/data/known-secrets.age`), encrypted with chiro's
[master key](#keys-and-passwords). Add entries in the web app, or in the container:

```bash
docker compose exec chiro chiro known-secrets add --type person --note me
docker compose exec chiro chiro known-secrets add --type iban
docker compose exec chiro chiro known-secrets list
```

Types: `person`, `address` ("Straße 1, 12345 Ort"), `date_of_birth`,
`phone`, `email`, `iban`, `tax_id`, `social_security`, `id_number`, `license_plate`, `other`.
`chiro known-secrets test FILE` prints a text with what the list finds replaced; `export` and `import`
move the list as plain YAML (never into the vault). A key that does not open the list stops
everything that needs it, and the cloud classifier sends nothing.

### PII detection

Presidio with GLiNER finds the personal data the known-secrets list does not know: the image
`ghcr.io/verbindolai/chiro-pii`, as the `pii` profile of `docker/compose.yaml` or a container of its
own (`CHIRO_PII_URL`). It keeps nothing, so several instances can share one. Its models (1.6 GB) download at the
first start, which takes a few minutes. chiro analyses every Redacted and Ask document in the
background, a few seconds a page; `/api/status` shows `piiDetection` to a browser signed in to chiro. Until a document is analysed,
no cloud client gets its redacted text. The models answer one call at a time; `/health` answers at
once, also while they work.

The models are loaded only while there are texts to read. Five minutes after the last one
(`CHIRO_PII_IDLE_MINUTES`) the service unloads them, and the next text waits while they load, some
seconds up to a minute on a small machine. Documents analysed before stay readable meanwhile.

The same service runs the injection scanner's classifier (`NeuralTrust/prompt-guard-oss-small`). chiro
asks it about every file's text after each sync and logs what it flags.

`chiro eval-redaction` measures redaction recall on labelled text, per type, for the known-secrets
list, the PII service and both together, and prints counts only. On invented data:

```bash
chiro eval-redaction --synthetic evals/pii-synthetic.jsonl
```

`--labels <folder>` reads your own labelled documents instead (`text/<doc>.txt` and
`labels/labels.jsonl`); run it where they are, with a read-only mount, since it sends each text to
the PII service.

## OCR

The server OCRs new inbox files in the background, one page at a time at low priority. Filed documents
get OCR only through the OCR page or `chiro ocr`, as plans for review:

```bash
docker compose exec chiro chiro ocr /vault --dry-run   # what needs OCR
docker compose exec chiro chiro ocr /vault             # one plan per document
docker compose exec chiro chiro apply /vault --all
docker compose logs chiro | grep OCR          # what the background did, and how long it took
```

`CHIRO_OCR=off` turns it off; `CHIRO_OCR_JOBS=2` reads two pages at a time, at the cost of the
server's responsiveness meanwhile. [cli.md](cli.md#ocr) says what OCR does to a file, and how to leave
folders out.

## Keys and passwords

chiro's environment holds one secret, its master key ([install.md](install.md#the-master-key) makes
it). Every other key and password is set in the web app where it is used, and the Server page lists
them. [configuration.md](configuration.md#keys-and-passwords) says where they are stored and names the
variables that can replace them.

- **Each change** is a record in the audit log (`tool: secret`, the name, never the value) and a
  push, urgent for a replaced or cleared one. A push you did not expect means someone else has a
  signed-in browser: sign out the browsers you do not know on the Passkeys page.
- **To move a key from `.env` into the web app**: set it there, remove the line from `.env`, and run
  `docker compose up -d`. Until then the one in `.env` counts.
- **When the master key does not open `secrets.age`** (another key, a damaged file), chiro uses none
  of its values and changes nothing in it; every page shows a warning bar. Put back the key it was
  made with. If that key is lost, move `secrets.age` aside, start chiro again, and set the values
  again. The backups' password then comes only from your own copy.
- **To change the master key**, export the known-secrets list with the old one (`chiro known-secrets
  export`), then import it and set every value in the web app again with the new one.

## Encryption

Off unless you turn it on. It has two parts in the web app:

- **Encrypt**, a box for each tier under **Policies**: ticked for the last tier (Sealed, unless `policies.yaml`
  names it otherwise), not for the others. It encrypts nothing by itself: while encryption is off,
  the column says so.
- **Turn on…**, on the **Encryption** page. The page then shows what is encrypted and holds the
  passkeys and the way to turn it off.

With it on, every document in a tier that allows it (below: an encrypted tier) is an
[age](https://age-encryption.org) file on disk, `… .pdf.age`. chiro holds only the public key: it
encrypts a document and can never open one again. You open it in the browser, where a touch of
your passkey unlocks the key for that tab, or anywhere with the recovery key and the `age` tool.
The other tiers stay plain files.

**What it costs.** chiro cannot read an encrypted document, so it is found by title, sender,
date, tags and folder, not by its text; it has no OCR, no thumbnail and no check for hidden text.
File names, folders and notes files (title, date, sender, tags, your own notes) are not encrypted:
nothing secret belongs in an encrypted document's title or notes. And without the recovery key and
without a passkey that can unlock, the documents are gone, for you as for everyone else.

**Allowing it for a more open tier** takes its documents from your AI clients: whatever the tier
gives them, they no longer see an encrypted document, not even its title, since chiro has no text
to give or to redact. The review before you save says so and asks for your confirmation.

**Turning it on** takes four steps, and a browser signed in with a passkey:

1. The page asks your passkey whether it can unlock (it must support the WebAuthn PRF extension:
   current iCloud Keychain, Google Password Manager, Windows Hello and most security keys do). One
   that cannot still signs you in; you then unlock with the recovery key.
2. The browser makes the key and shows it once, as 24 words and as one line for the `age` tool,
   to download or print. This is the recovery key. chiro never has it. Keep it off the server:
   printed, or in a password manager.
3. The page asks for three of the 24 words. There is no way past this step.
4. A touch of your passkey turns encryption on. chiro checks that touch like a sign-in, and
   checks that your key opens what it encrypts.

Nothing is encrypted yet. The Encryption page says how many documents are in encrypted tiers and
offers **Encrypt them…**, a plan you review and apply like any other. From then on:

- **Filing into an encrypted tier encrypts.** A plan that takes a document there (filing from the
  inbox, an import, a move, a restore from the trash, a `tier` set on the document) ends with an
  `encrypt` operation. Until then the document was plain on the server: an upload, a share and a
  scan all arrive readable. A file you put into an ID folder there yourself is encrypted at
  chiro's next sync, when it gets its notes file.
- **A tier that changes under documents** takes them into an encrypted tier without a plan of their
  own. Changed in the web app (a folder's settings, the policies), chiro makes the plan that
  encrypts what the change took there and says so; it waits under Plans for your **Apply**. Changed outside
  chiro (a folder note or `policies.yaml` edited by hand), the documents stay plain until you
  apply **Encrypt them…**: the doctor lists each as a problem, and its daily check pushes it.
- **Allowing or stopping a tier's encryption** changes no file by itself. After you save, chiro
  makes a plan that encrypts the tier's documents, or one that decrypts them with your key. Until
  you apply it they stay as they are; new documents follow the new setting at once.
- **The trash follows.** OCR keeps the scan it replaced in the trash, with the same pages: it is
  encrypted with its document, and decrypted with it. A document trashed from an encrypted tier
  before it was encrypted is part of **Encrypt them…** and of the doctor's list.
- **What chiro had read goes.** With the file, chiro deletes the document's text and pictures from
  its cache, from what a model was sent (`.chiro/sent/`), from `audit/released/` and from the undo log.
  The records themselves stay. An undo that would write earlier text back loses that step and says so.
- **Viewing.** A document's page shows **Unlock to view**. After your passkey's touch the browser
  fetches the age file, decrypts it and shows it: PDFs, images, text and Markdown on the page,
  anything else as a download. The key is used for this one document. Tick **Keep unlocked in this
  tab for 5 minutes** and it stays in that tab's memory until 5 minutes after its last use, and is
  gone on **Lock**, on signing out, a reload or a closed tab.
  Reading counts as use; when the tab locks, the document leaves the page with it.
- **Taking a document out of the encrypted tiers decrypts**, and needs your key: the plan's button reads
  **Unlock and apply**. The browser decrypts the file and hands it to chiro, which checks it
  against the hash it kept (`plain_sha256`). Undoing a plan that encrypted works the same way.
  `chiro apply` cannot apply such a plan and says so. A plan of a client or a mirror that moves an
  encrypted document to a tier that is not encrypted leaves it as it is, and it keeps counting as
  the last tier; the Encryption page lists such documents under **Fix this…**.
- **Passkeys.** The page lists your passkeys and which can unlock. **Allow…** beside a passkey that
  this device holds lets it unlock too: you unlock with a passkey that already can or with the recovery
  key, then touch the new passkey, which chiro checks like a sign-in. A passkey removed on
  the Passkeys page no longer unlocks here. One that syncs unlocks on every device it syncs to.
  **Stopping or removing a passkey does not change the vault's key**: chiro deletes the copy of
  the key that was wrapped for it, but an older copy of the vault (a backup, a mirror's folder)
  still holds that wrap, and whoever has the passkey can open it. After a theft, see the table
  below.
- **A plan or a change to the passkeys** uses the key once and does not keep it.
- **The recovery key** can be tested on the Encryption page: it says whether the copy you kept is
  this vault's key. The browser checks it; nothing is sent to chiro and nothing is unlocked.
- **Every change** (on, off, a passkey let in or stopped) is in the journal and the audit log
  (`tool: encryption`) and sends a push. One you did not expect means someone else has a signed-in
  browser: sign out the browsers you do not know on the Passkeys page. A signed-in browser without
  one of your passkeys can stop a passkey from unlocking, and nothing more. It cannot turn
  encryption on, let a passkey in or decrypt, and it cannot make itself a passkey to do so: a new
  passkey, on this device or by a link for another, takes the touch of one you have, and every
  new passkey sends a push, however it was made.
- **The key chiro encrypts to is the one you turned on.** `encryption.yaml` lies in the vault,
  where a synced device or anything else with the folder could put another public key into it.
  So chiro notes the public key in its data folder when you turn encryption on, and holds the
  file against it before every plan. If the file names another key, is gone or cannot be read,
  chiro encrypts nothing, refuses every plan that would file a document into an encrypted tier (it
  would lie there plain), sends an urgent push, and the doctor says what to do. A vault that
  arrives with encryption on (restored, or moved to a new server) has no noted key there yet:
  chiro notes the file's key at first sight and tells you by push. Without a data folder the
  note lies in the vault's `.chiro/`, which only helps against what cannot write there. If chiro
  cannot write the note at all, it does not turn encryption on; for a vault that arrives
  encrypted it tells you by push, and the doctor lists it until the folder can be written.
- **Turning it off** takes **Decrypt all and turn off…** on the Encryption page: a plan that decrypts
  every document, applied with your key, and then the switch. Turning it on again makes a new key and a new recovery key.
- **The doctor** lists, as problems, a document of an encrypted tier that is not encrypted (the trash
  included, and a file there that has no notes file yet), an `encryption.yaml` that is gone,
  unreadable or names another key, a key chiro cannot note, and a plain file left under
  `.chiro/encrypting/` by a plan that broke off; and, as a notice, a document that is
  encrypted though its tier is not.

**Without chiro**, with [age](https://age-encryption.org) or [rage](https://github.com/str4d/rage)
and the file you downloaded:

```bash
age -d -i chiro-recovery-key.txt -o letter.pdf "2026-06-03 Dr. med. Sabine Roth - Arztbrief Blutbild.pdf.age"
```

**What it protects.** From the moment a document is encrypted: a copy of the disk or of a
provider's snapshot, a backup at any target (even with the backups' password), a leak of the vault
folder, and someone with a shell on the host who looks into files.

**A host name of its own.** A passkey belongs to a host name, not to a port, and the salt chiro
asks it with is in `encryption.yaml`, which is no secret. Another web application under the same
host name (another port on the same machine) or under a subdomain of it can ask your passkey the
same question, and with your touch there get the secret that unwraps the vault's key. Give chiro
a host name of its own: nothing else under this host name or its subdomains. Or unlock with the
recovery key only and let no passkey unlock.

**What it does not protect:**

- **Against whoever controls the running chiro.** The server hands your browser the code that
  decrypts. Someone who can change that code, or the server's image, can make it send the key or
  the document elsewhere the next time you unlock.
- **What was plain before.** A document that lay on this disk unencrypted left traces that
  encrypting does not wipe: the file system's free space; earlier backup snapshots, which hold
  the plain file, and the logs as they were then, until restic prunes them; and the Chat page's
  conversations in chiro's data folder (`chat/`), which hold the document text their models were
  given, until you remove them or their days run out.
- **Names**: file names, folders, titles, senders, dates, tags and your notes.
- **Against changes.** Whoever can write the vault can swap an encrypted file for another.
  Encryption keeps a document secret; it does not prove that it is untouched.
- **An unlocked device** with a signed-in browser and a passkey that unlocks: that is you.

**Another server.** A passkey belongs to the address it was made for, so on a server with another
host name the old ones neither sign in nor unlock. `encryption.yaml` travels with the vault (and
in every backup), so: enroll a passkey on the new server (`chiro passkeys enroll`), open
Encryption, choose **Allow…** beside it and enter the recovery key. A server that
keeps the old host name keeps the old passkeys.

| Lost | What still works | What to do |
|---|---|---|
| One device or passkey | Every other passkey that can unlock, and the recovery key | Remove the passkey on the Passkeys page. If someone else may be able to use it (a security key whose PIN they know, a phone they can unlock), the vault's key is no longer yours alone, since removing the passkey does not change it: decrypt all, turn encryption off and on again, and keep the new recovery key |
| Every passkey | The recovery key | Enroll a passkey from the server's shell, then choose **Allow…** beside it under Encryption and enter the recovery key |
| The recovery key | Every passkey that can unlock | Nothing shows the key again. Decrypt all, turn encryption off and on again: that makes a new key |
| The recovery key and every passkey | Nothing | The encrypted documents are lost; the backups hold the same encrypted files |
| The server | The backup, with the recovery key | Restore, then as for another server |

`./gradlew :tools:sample-vault-gen:run --args="<folder> docs/vault-format/starter-scheme.yaml encrypted"`
writes a sample vault with encryption on and prints its throwaway recovery key, for trying the
viewer without the setup.

## Backups

[install.md](install.md#6-backups) sets them up. After the first snapshot, and then every 30 days,
chiro restores the last snapshot whole into `/data/restore-check` and compares every document file
with the `sha256` in its notes file; every 7 days `restic check` reads a twelfth of the repository's
data. Both show on the Backups page, go into the audit log, and push when they fail. **Test a
restore** in a target's menu starts one at once. A test restore needs the
vault's size free for a few minutes; `CHIRO_RESTORE_CHECK_DIR` names another place.

A run that was killed can leave its lock in the repository. The next backup removes it once restic
counts it as stale, which takes 30 minutes.

### Restoring

From any machine with restic that reaches the backup, or through the image (while the backups have
no password, every command takes `--insecure-no-password`):

```bash
docker run --rm -it --entrypoint restic -e RESTIC_REPOSITORY=/backup/chiro \
  -v /path/to/backups:/backup:ro ghcr.io/verbindolai/chiro:release --insecure-no-password snapshots
```

`restic restore <id> --target /restore` (with a folder mounted there) brings a snapshot back,
`--include '/vault/10-19 …'` a part of it; `restic mount` shows every snapshot as folders. Restore
into an empty folder and point an instance at it, rather than over the live vault: chiro then reads
the restored vault as it is, its notes files tell it every document's hash, and `chiro doctor`
checks it.

## The doctor

The Doctor page checks the vault against its format, once a day by itself and when you choose
**Check now**. `chiro doctor` runs the same check on the command line. A check changes nothing. It
covers every document, the inbox and the trash too, so it counts more than the Overview's filed ones.
Two filed documents are the same when their files have the same SHA-256 checksum: the title, the notes
and the folder don't count, and a second scan of the same page is another document.

- **Fix this first**: a document may be lost or unprotected. "May be damaged" means the daily full scan
  saw a file change while its size and time stayed the same, which an edit does not do. Bring the file
  back from a backup ([Restoring](#restoring)) and put it in the same place: chiro compares it with the
  checksum in its notes file. If the change was yours, choose **The change was mine…** and chiro takes
  the file as it is now.
- **For you to decide**: nothing is lost, but only you know what is right. For two documents with the
  same content, **Compare…** shows both: trash one, or choose **Keep both** and the doctor stops
  asking until there is a further copy. chiro remembers that in its data folder, and `chiro doctor`
  leaves these out too. For a PDF with hidden content, **Ignore…** shows what is hidden, scripts
  included, and stops the doctor from asking until the file changes. No flag is set, so nothing changes for AI clients, and
  the hidden text stays out of what they read. **Mark them…** instead puts the PDFs in quarantine: AI
  clients need your approval to read them.
- **Notes**: valid, and nothing to do, such as folder numbers that are not used.

`chiro doctor` calls the first two groups problems and exits with 1 when there are any. PDFs with
hidden content that is not marked yet are among the notices there; on the page they are for you to
decide, because one plan marks them all.

## Offline access

Offline access keeps chosen documents on a phone or computer, encrypted, and opens them there without
a connection. It is a preview and only reads: uploads, edits, approvals and chat need the server.
Set `CHIRO_OFFLINE_PREVIEW=on` and open chiro at its HTTPS address. On a phone, install the app and
use it from its icon. Each browser profile and each installed app has its own storage.

### Set up a device

1. Open **Offline access** from the archive menu (**More** on phones) on the device itself. Upload or
   discard pending shares first.
2. Choose **Set up this device** and pick the areas you need. **Include up to** sets the highest tier.
   Tiers without **Offline access** under **Policies** are left out. **Only titles and details** leaves
   the files on the server.
3. **Download to this device** asks for your passkey and starts the download. Keep chiro open until
   the page says **Ready offline**. An interrupted download goes on where it stopped.

chiro only stores documents where the browser promises not to delete them by itself. Chrome promises
that to an installed app. If chiro refuses the setup, install it as an app, open it from its icon and
try again.

Later, open chiro as always. When the server does not answer, the app opens the offline documents
instead. **Open offline documents** on the loading page does not wait for that, and the address
`/offline` opens them at any time. The passkey unlocks them. Search covers
titles, senders, folders, tags, types and notes. A check marks a document that opens offline;
**Older copy** and **Needs connection** mark the others.

A passkey has to support PRF to unlock files. If yours does not, open **Unlock with** during setup and
choose another one, or add one with a different provider on **Passkeys**. To find out beforehand,
use **Test this device first**: it stores a made-up ticket that you can open in airplane mode.

### Keep it current

chiro syncs when you unlock the documents, every few minutes while they are open, and on **Sync
now**. The documents' key is needed for that, so nothing syncs while chiro is closed or locked.
A sync fetches changed files only. First it removes what left the selection: a document that moved
to another area, a stricter tier, a quarantine. A device that has been offline still shows the older
state until its next sync.

**Change selection** needs your passkey again. A narrower selection applies on the device at once.
After five idle minutes, on **Lock** and when you sign out, the documents lock. An expired
sign-in does not keep you from reading what is stored; only the sync waits for you to sign in.

### Choose which tiers may be kept offline

**Policies** has a box **Offline access** for each tier. It is on for every tier but the last
(Sealed). Take it away, and each device removes the tier's documents at its next sync. Allow a tier
again, and a device adds its documents only after you confirm the selection there: **Change
selection**, then **Save selection** with your passkey.
Folder mirrors ignore this box: they copy every tier up to their own limit.

### Encrypted documents

An encrypted document goes with its tier: if you allow the tier offline, the device keeps the
encrypted file. A lock marks it in the list, in place of the check. Opening it asks for your passkey
once more, each time, and its notes show only then. Title, sender and folder are visible once the
offline documents are unlocked. AI clients still get nothing of it.

The passkey has to be one that can unlock your vault's key: **Encryption** lists them and adds more.
Add yours there and sync if chiro says that it can't open encrypted documents.

### Remove or retire a device

| Action | What it does |
|---|---|
| **Remove from this device** | Deletes the documents, their key, shared files that still wait and the registration here. Works offline; the device then stays in the list on **Mirrors** until you retire it. |
| **Retire** on **Mirrors** | Ends the sync of a device from anywhere. The device deletes its copy the next time it reaches the server. |

Retiring cannot reach a device that stays offline. If you lose one, retire it and remove its
passkey on **Passkeys**; its copy stays protected by the passkey on that device.

### What is stored

- Files, titles, notes and folder names are encrypted with a random key of this device. The
  passkey protects that key. Readable are only random names, sizes and what is needed to unlock.
- Files are complete originals, including personal data that an AI client would get redacted.
  An agent that controls your unlocked browser sees what you see.
- The browser promised to keep the documents when space runs low, and chiro asks again at each
  unlock. A device from before chiro asked shows a warning while it has no such promise. Nothing
  protects the documents when you clear the browser's data for chiro or uninstall the browser.
- If the browser cannot open its storage, chiro shows the browser's exact error on the offline page.
  Close chiro completely and open it again, or restart the device, before you remove anything.
- The app itself is stored apart from the documents. If only the app is lost, chiro stores it again
  the next time you open it with a connection.
- When the documents are gone, chiro says so at its next start and offers to set the device up again.
  **Mirrors** shows the device as **Documents deleted**, with the time it noticed, and the server's
  log has a line about it. If all of chiro's data in the browser was cleared, the device cannot
  notice: **Offline access** then lists the devices that are set up, so you can tell. Your vault is
  never changed.
- Files that other apps share with chiro are encrypted as they arrive, names included. The page the
  share opens also has them in memory, so with a connection you add them without unlocking. If you
  leave that page first, they wait until you unlock and add them.
- Sharing works without a connection too; adding needs one. A device that was set up before chiro
  could encrypt shares takes them without a connection only after you unlock its offline documents
  once. Until then a share is only in memory: if you leave the page before adding it, share it again.
- The server keeps each device's name, selection, public key, last complete sync, and whether its
  browser keeps or deleted the documents, in `device-mirrors.json` in the data folder, outside the vault. If that file is lost or the vault's
  folder is replaced, devices stop syncing until you set them up again.

## Mirrors

**Who can read the files?** An AI agent with read access to a folder mirror, the vault or a
download can read originals, names and notes directly. This bypasses chiro’s redaction, approval
and audit log. A Redacted file still contains the original data. Opening an Ask file in a file
manager needs no approval. Keep those folders, mounted shares and downloads out of reach of the
agent’s account, shell and tools. Use MCP to give it access through chiro. An agent controlling
an unlocked browser can also see what you see.

A mirror is a folder that a sync tool carries to your devices:
chiro fills it with the original files of the filed documents up to the mirror's tier and in its
areas, with their notes files, and keeps it in
step, one way. The list is `00-09 System/01 Chiro/mirrors.yaml`, edited on the web app's
**Mirrors** page. Each lies in chiro's data folder, `/data/mirrors/<name>` (`CHIRO_MIRRORS` names
another folder; never one inside the vault).

- **One way.** A file a device deletes comes back; a file a device changes goes aside and the
  vault's version comes back: Markdown into the mirror's `Changed/`, where it waits, other files
  into `Inbox/`. Nothing in a mirror changes the vault.
- **The brake.** A run that would remove more than 10 files and more than 10 % of a mirror at once
  waits, with a push, until you confirm on the Mirrors page.
- **Write-back**, off unless you tick it in a mirror's form: a device's edits to notes files and Markdown documents, and its moves, renames and deletes of
  documents, come back as plans for you to review; the device keeps its version while the plan
  waits. A sync tool's conflict copy of a notes file or a Markdown document becomes a plan too; any
  other is set aside in `Changed/`. None is imported as a new document.
- **Inbox.** What a device puts into a mirror's `Inbox/` comes into chiro's inbox about a minute
  later, with a suggestion.

**Syncthing**, two folders per mirror:

1. `<data folder>/mirrors/<name>` as **Send Only**, with `Inbox` and `Changed` in its ignore
   patterns, shared with the device, where it is **Receive Only**. A device then never sends
   chiro's files back. For a mirror with write-back, make it **Send & Receive** on both sides,
   still ignoring `Inbox` and `Changed`.
2. `<data folder>/mirrors/<name>/Inbox` as **Send & Receive** on both sides: a file dropped on the
   device arrives, and its removal after the import reaches the device.

**A cloud without a headless client** (pCloud, for one): rclone carries the folder there one way,
on a schedule, and a second line brings its `Inbox` back:

```bash
rclone sync <data folder>/mirrors/<name> pcloud:chiro --exclude '/Inbox/**' --exclude '/Changed/**' --exclude '.*'
rclone move pcloud:chiro/Inbox <data folder>/mirrors/<name>/Inbox --exclude '.*'
```

`rclone sync` overwrites what a device changed in the cloud, so leave write-back off for such a
mirror.

## Trying chiro on the sample vault

`sample-vault/` is a fictional vault for tests and demos, generated by
`./gradlew :tools:sample-vault-gen:run`. Copy it into an instance's vault folder to try chiro with
documents in it. From a Mac, `COPYFILE_DISABLE=1` and `--no-xattrs` keep `._*` files out of the
copy (chiro would take each for a new document); `.chiro/` and `.obsidian/` stay behind:

```bash
COPYFILE_DISABLE=1 tar -C sample-vault --no-xattrs --exclude=./.chiro --exclude=./.obsidian -cf - . \
  | ssh <server> 'd=/path/to/test/vault; rm -rf "$d"; mkdir -p "$d"; tar -C "$d" -xf -'
```

Its two AI clients use the sample tokens `sample-token-claude-desktop` (cloud, Open) and
`sample-token-local-agent` (local, Redacted). They are public, so never use the sample vault's
`clients.yaml` on an instance others can reach, and put a raised limit back after a test.
