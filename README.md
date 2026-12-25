# <picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/wordmark-dark.png"><img alt="chiro" src="docs/images/wordmark-light.png" width="97" height="38"></picture>

[![CI](https://github.com/verbindolai/chiro/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/verbindolai/chiro/actions/workflows/ci.yml?query=branch%3Amain)
[![Latest release](https://img.shields.io/github/v/release/verbindolai/chiro?label=release)](https://github.com/verbindolai/chiro/releases/latest)
[![Licence: AGPL-3.0-only](https://img.shields.io/badge/licence-AGPL--3.0--only-blue)](LICENSE)
[![Image on ghcr.io](https://img.shields.io/badge/image-ghcr.io%2Fverbindolai%2Fchiro-2496ED?logo=docker&logoColor=white)](https://github.com/verbindolai/chiro/pkgs/container/chiro)

A self-hosted document archive whose source of truth is a plain folder: your letters, bills,
contracts and statements as PDFs, images and Markdown, in [Johnny.Decimal](https://johnnydecimal.com)
folders, each document with a small Markdown notes file beside it. chiro puts a web app, search,
OCR, backups and an AI gateway on top of that folder. Every client, AI or synced device, passes
one gate that limits what it sees and turns every change it wants into a plan you approve.

**[Read the documentation](https://verbindolai.github.io/chiro-docs/)** or go to the
[quick start](#quick-start).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/vault-dark.png">
  <img alt="The vault view of chiro's web app in tiles: the areas of the fictional sample vault in colour, its documents by tier, and the latest documents with their first pages" src="docs/images/vault-light.png">
</picture>

## What it does

- **Plain files, no lock-in.** The vault is an ordinary folder you can open in a file manager, back
  up with anything, or read as an [Obsidian](https://obsidian.md) vault. The
  [vault format](docs/vault-format.md) is documented, with JSON Schemas.
- **An inbox that files.** Uploads, scans, phone photos and files from a synced folder get OCR
  (German and English) and a suggestion of where they belong, learned from what you filed before.
- **Search** by words and, with [Ollama](https://ollama.com), by meaning.
- **An AI gateway (MCP)** for Claude Desktop, Claude Code or a local agent. Each client has a limit:
  a cloud client gets Open documents in full, Redacted ones with names, IBANs and addresses
  replaced, Ask ones only after you approve, and Sealed ones never.
- **A chat in the web app** with a model at Anthropic, at any OpenAI-compatible provider or on your
  own machine. It passes the same gate as every other client.
- **Plans for every change.** Filing, renaming, OCR, or what a client wants to change: you review a
  plan, it is applied all or nothing, and you can undo it.
- **Backups and mirrors.** Nightly [restic](https://restic.net) backups with regular test restores,
  and folders with a part of the archive for Syncthing or rclone to carry to other devices.
- **On your phone.** The web app installs there, takes photos and shared files (sharing on Android
  only), and tells you when a client waits for your approval. Reading documents offline is a preview.
- **Optional encryption** for the tiers you choose: [age](https://age-encryption.org) files that the
  server itself cannot open, only your passkey or your recovery key.
- **Prompt-injection defences.** Text hidden in a PDF is left out of what a model reads, and
  documents that look like instructions to a model wait for your approval.

## Screenshots

All from the fictional sample vault.

<table>
  <tr>
    <td width="50%" valign="top">
      <img alt="The inbox: a scanned invoice, OCR'd, with chiro's suggestion of folder, title, date and correspondent" src="docs/images/inbox.png"><br>
      <b>Inbox.</b> A scan, OCR'd, with a suggestion of where it belongs.
    </td>
    <td width="50%" valign="top">
      <img alt="A document's What a client sees tab: the text a cloud AI client gets, with the address, name, licence plate and IBAN replaced by placeholders" src="docs/images/client-view.png"><br>
      <b>What a client sees.</b> A Redacted document as a cloud AI client gets it.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img alt="Two plans from an AI client waiting for review: new titles and tags for four documents, and a new note" src="docs/images/plans.png"><br>
      <b>Plans.</b> An AI client's changes wait for you to apply or reject them.
    </td>
    <td width="50%" valign="top">
      <img alt="The approval page on a phone: a client asks for a payslip, the page shows the exact redacted text it would get, then Allowed once" src="docs/images/approval-phone.png"><br>
      <b>Approval on the phone.</b> An Ask document leaves only once you allow it.
    </td>
  </tr>
</table>

## Security model

chiro keeps your documents on your server. They leave it only through what you set up, such as an AI
client or provider, a backup target, a mirror or a device with offline documents.

The gate checks every request of a client against its tier limit and the document's tier, and writes
it to an audit log in the vault. The text of Redacted and Ask documents is redacted before it goes to
a cloud model, with your own list of names and numbers and with an optional detection service that
runs beside chiro. Without that service, cloud clients get Open documents only. The detection can
miss something, so use Ask or Sealed for what must not get out. An agent that can open the vault's or a
mirror's files directly passes no gate at all.

You sign in with a passkey; there are no passwords. The keys chiro needs for other services are
stored encrypted and never shown again. [Permissions and access](https://verbindolai.github.io/chiro-docs/security/)
describes what chiro protects against and what it cannot. To report a vulnerability, see
[SECURITY.md](SECURITY.md).

## Quick start

chiro needs Docker with Compose 2.24 or newer and about 2 GB of memory. To use it from other
devices it also needs an https address with a name, since passkeys work only there;
[Tailscale](https://tailscale.com)'s `tailscale serve` is the easiest way. In a folder of its own:

```bash
curl -fsSLO https://raw.githubusercontent.com/verbindolai/chiro/main/docker/compose.yaml
curl -fsSL -o .env https://raw.githubusercontent.com/verbindolai/chiro/main/docker/.env.example
mkdir -p vault data     # chiro runs as 1000:1000; CHIRO_UID and CHIRO_GID in .env change that
# set CHIRO_PUBLIC_URL in .env to your https address, or leave it empty for http://localhost:8090
docker compose up -d
docker compose exec -T chiro chiro keygen >> .env   # the master key; keep a copy offline
docker compose up -d
docker compose logs chiro | grep -A5 Setup:
```

Open the setup link at that address right away: whoever opens it first becomes the owner. It makes
your passkey and then the vault, from starter folders in German or English or from a folder you
already have. Search by meaning and redaction for cloud clients are
[optional services](docs/install.md#7-optional-services) you switch on in `.env`.

## Documentation

The [documentation site](https://verbindolai.github.io/chiro-docs/) is the user guide: setup, filing,
search and chat, permissions, mirrors and backups. The details for whoever runs the server are in
this repository:

- [Installing chiro](docs/install.md)
- [Running chiro](docs/operations.md)
- [Configuration](docs/configuration.md): every setting, and where chiro keeps its files
- [The chiro command](docs/cli.md)
- [The vault format](docs/vault-format.md)

## Status

chiro is at v1.x and runs one real archive every day, its author's, of a few hundred documents. It
has one owner per instance and runs on amd64 and arm64. It was built for a German household's
papers: the detection of personal data is made for German documents and is less reliable in other
languages. The web app is in English. Expect rough edges, and read the
[release notes](https://github.com/verbindolai/chiro/releases) before you update.

## Develop

Needs JDK 25, Node 26 and pnpm (version pinned in `web/package.json`).

```bash
./gradlew ktlintFormat build         # format, compile and test everything Kotlin
cp -R sample-vault my-vault          # a copy of the fictional sample vault to work on
CHIRO_VAULT=$PWD/my-vault ./gradlew :server:run      # server on http://localhost:8080
cd web && pnpm install && pnpm dev   # web app on http://localhost:5173, proxies to :8080
```

Sign the browser in with a passkey: `./gradlew :cli:installDist`, then
`cli/build/install/chiro/bin/chiro passkeys enroll my-vault --name Dev`, and open the link it prints
on port 5173.

`pnpm build` writes `web/dist`, which the next Gradle build bundles into the server.

```
core/      Kotlin: vault model and logic shared by server and CLI
server/    Kotlin/Ktor: API, web app host, the MCP gateway (/mcp)
cli/       Kotlin: admin CLI that runs on the server
web/       React + TypeScript (Vite), bundled into the server image
pii/       Python: the PII service (Presidio, GLiNER) and the injection classifier
docker/    the reference compose file and its .env.example
docs/      install, operations, configuration, the CLI, the vault format, UI style guide
sample-vault/            fictional vault for tests and demos (generated, don't edit)
tools/sample-vault-gen/  the generator for sample-vault/
evals/     question sets with known answers, and a prompt-injection corpus
```

Every document, name, IBAN and address in this repository is invented. Please keep it that way:
see [CONTRIBUTING.md](CONTRIBUTING.md).

## Licence

Copyright © 2026 verbindolai. chiro is free software under the [GNU Affero General Public License v3.0 only](LICENSE)
(AGPL-3.0-only): you may use, change and share it, and if you run a changed version as a service for
others, you must offer them its source. Contributions are accepted under a contributor licence
agreement, see [CONTRIBUTING.md](CONTRIBUTING.md). Third-party components and their licences are
listed in [NOTICE.md](NOTICE.md).

Johnny.Decimal is a trademark of Coruscade Pty Ltd. chiro is an independent project that works with
the [Johnny.Decimal](https://johnnydecimal.com) system. It is not affiliated with Johnny.Decimal or
endorsed by it.
