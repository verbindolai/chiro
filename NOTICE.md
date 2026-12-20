# Third-party software and models

chiro itself is licensed under the AGPL-3.0-only ([LICENSE](LICENSE)). It is built on, and its
images contain, the software below, each under its own licence. All of it may be combined with
and distributed beside chiro under the AGPL. Checked 2026-12-20; Dependabot keeps the versions
current, so check a component's own licence when it changes.

## The server and CLI (Kotlin, in `ghcr.io/verbindolai/chiro`)

| Component | Licence |
|---|---|
| Kotlin standard library, kotlinx (coroutines, serialization, datetime, io) | Apache-2.0 |
| Ktor, Netty, OkHttp, Okio, Jackson, Reactor, OpenTelemetry API | Apache-2.0 |
| Apache PDFBox, Apache Lucene, SnakeYAML Engine, Clikt, Mordant, webauthn4j, jagged (age) | Apache-2.0 |
| Bouncy Castle, Anthropic Java SDK, MCP Java SDK, json-schema-validator (optimumcode), SLF4J | MIT |
| Logback | EPL-1.0 or LGPL-2.1 (used under LGPL-2.1) |
| JNA | Apache-2.0 or LGPL-2.1-or-later |
| Reactive Streams | MIT-0 |

The full list with versions: `./gradlew :server:dependencies --configuration runtimeClasspath`.

## The web app (bundled into the server)

| Component | Licence |
|---|---|
| React, React DOM | MIT |
| marked | MIT |
| age-encryption (typage), which opens encrypted documents in the browser | BSD-3-Clause |
| noble (hashes, curves, ciphers, post-quantum), scure (base, bip39) | MIT |
| PDF.js (`pdfjs-dist`), which draws a decrypted PDF, with its character maps (Adobe, BSD-3-Clause) | Apache-2.0 |
| PDF.js's standard fonts: Foxit's, and Liberation Sans | BSD-3-Clause, and GPL-2.0 with Red Hat's font exception |
| PDF.js's JBIG2 and JPEG 2000 decoders (PDFium's JBIG2, OpenJPEG) | BSD-3-Clause, and BSD-2-Clause |

The fonts are separate files that PDF.js loads for a PDF that names a standard font without
carrying it; chiro's code does not link them. The licence texts of the fonts, the character maps
and the decoders are served beside them, under `/pdfjs/`.

## Programs in the image

| Component | Licence |
|---|---|
| Eclipse Temurin JRE 25 | GPL-2.0 with Classpath Exception |
| OCRmyPDF | MPL-2.0 |
| Tesseract OCR and its German and English data | Apache-2.0 |
| Ghostscript (used by OCRmyPDF) | AGPL-3.0 |
| restic | BSD-2-Clause |
| rclone | MIT |
| tini | MIT |

The image's operating system and these programs come from Ubuntu's archive (the base of
`eclipse-temurin:25-jre`) or from the projects' own releases, unchanged. Their source is available
there (`apt-get source <package>` for Ubuntu's).

## The PII service (`ghcr.io/verbindolai/chiro-pii`)

| Component | Licence |
|---|---|
| Python 3.12 | PSF-2.0 |
| Microsoft Presidio Analyzer | MIT |
| GLiNER | Apache-2.0 |
| spaCy, and its model `de_core_news_md` 3.8.0 (in the image) | MIT |
| PyTorch | BSD-3-Clause |
| Hugging Face Transformers | Apache-2.0 |
| Flask | BSD-3-Clause |

## Models downloaded at the first start

These are not part of chiro or its images. The PII service downloads them from Hugging Face into
its model folder; chiro asks Ollama to pull its embedding model. Their own terms apply to you.

| Model | Used for | Licence |
|---|---|---|
| [`urchade/gliner_multi_pii-v1`](https://huggingface.co/urchade/gliner_multi_pii-v1) | finding personal data | Apache-2.0 |
| [`NeuralTrust/prompt-guard-oss-small`](https://huggingface.co/NeuralTrust/prompt-guard-oss-small) | the injection classifier | MIT |
| [`embeddinggemma`](https://ollama.com/library/embeddinggemma) (Google EmbeddingGemma 300M) | search by meaning, in Ollama | [Gemma Terms of Use](https://ai.google.dev/gemma/terms) and its prohibited use policy |

Some other GLiNER models (for example `urchade/gliner_multi`, v1) are licensed for non-commercial
use only (CC BY-NC 4.0). If you change `pii/conf/gliner.yaml` to another model, check its licence.
`CHIRO_EMBED_MODEL` picks another embedding model in Ollama, under that model's terms.

## Johnny.Decimal

chiro files documents in the [Johnny.Decimal](https://johnnydecimal.com) system. Its author licenses
the system for anyone to use for any purpose, commercial use included
([licence](https://johnnydecimal.com/licence)). chiro implements it in its own code and words: its
starter folder structure is chiro's own, not taken from Johnny.Decimal's published systems.
Johnny.Decimal is a trademark of Coruscade Pty Ltd. chiro is not affiliated with Johnny.Decimal or
endorsed by it.
