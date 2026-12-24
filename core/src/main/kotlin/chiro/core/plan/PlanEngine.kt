package chiro.core.plan

import chiro.core.encryption.AgeFile
import chiro.core.encryption.Encryption
import chiro.core.encryption.Sealed
import chiro.core.encryption.SentTexts
import chiro.core.encryption.Traces
import chiro.core.journal.JournalEvent
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrText
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.text.NoteText
import chiro.core.util.DurableFile
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Filed
import chiro.core.vault.Flags
import chiro.core.vault.FolderNote
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The only write path into the vault: plan, review, approve, apply. [propose] checks
 * operations against the vault and its policies and works out their effects without changing
 * anything; [apply] re-checks every file the plan touches, runs the operations, rolls back what
 * it did if one fails, and returns the journal events and the undo record.
 */
class PlanEngine(
    private val root: Path,
    private val snapshot: VaultSnapshot,
    private val policies: Policies?,
    private val clock: Clock = Clock.systemUTC(),
    /** Where "today" is, for holds and the dates written into notes files: the system's zone (`TZ`). */
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** The vault's `encryption.yaml`; null while encryption is off. */
    private val encryption: Encryption? = null,
    /**
     * Why chiro encrypts nothing though encryption is on: `encryption.yaml` is gone, unreadable or
     * names another key than the one chiro noted. A plan that would file a document into a tier
     * that is encrypted is refused with it, since the document would lie there plain.
     */
    private val encryptionRefused: String? = null,
) {
    private val resolver =
        policies?.let {
            TierResolver(it, snapshot.folderNotes, LocalDate.ofInstant(clock.instant(), zone))
        }
    private val byId: Map<String, Document> = snapshot.documents.mapNotNull { d -> d.meta.id?.let { it to d } }.toMap()

    /** The tiers of what lies in the trash: a folder that is gone still counts by the note it left there. */
    private val gone =
        policies?.let {
            TierResolver(it, snapshot.folderNotesWithTrashed(), LocalDate.ofInstant(clock.instant(), zone))
        }

    /** Folder notes the plan being proposed creates, so tiers below them count them. */
    private val createdNotes = mutableMapOf<String, FolderNote>()

    /** What an applied plan still has to clear away once every operation went through. */
    private val afterApply = mutableListOf<() -> Unit>()

    /** The texts a model was sent, by the documents they may hold text of: read when a plan first encrypts. */
    private val sentTexts =
        SentTexts(
            root,
            snapshot.systemFiles
                .firstOrNull { it.endsWith("/policies.yaml") }
                ?.let { root.resolve(it.substringBeforeLast('/')).resolve("audit") },
        )

    data class Applied(
        val events: List<JournalEvent>,
        val undo: UndoRecord,
        /** The documents the plan left encrypted: no log keeps their text ([UndoLog.redact]). */
        val sealed: Set<String> = emptySet(),
        /**
         * Those of [sealed] that are files by their name, not Markdown documents: what an undo
         * record that does not say so itself ([UndoRecord.notes]) takes an `edit_note` of theirs for.
         */
        val notesOnly: Set<String> = emptySet(),
    )

    // ------------------------------------------------------------------ propose

    fun propose(
        ops: List<Op>,
        by: String,
    ): Plan {
        val client = by.startsWith("client:") || by.startsWith("mirror:")
        val reasons = mutableListOf<String>()
        val risks = mutableListOf<String>()
        // One risk per decrypted document, or one line for many of them.
        val decrypting = mutableListOf<String>()
        val effects = mutableListOf<Effect>()
        val before = sortedMapOf<String, String>()
        val current = mutableMapOf<String, Document>()
        val createdFolders = mutableSetOf<String>()

        /** Folders an earlier operation of this plan removes. */
        val removedFolders = mutableSetOf<String>()
        createdNotes.clear()

        /** Documents an earlier operation of this plan brings in, with the file that holds their bytes now. */
        val created = mutableMapOf<String, Path>()
        val prepared = prepare(ops)

        /** Folders an earlier operation of this plan renames, old path to new, in order. */
        val renames = mutableListOf<Pair<String, String>>()

        /** True while chiro checks the `encrypt` and `decrypt` it adds itself, whoever made the plan. */
        var adding = false

        /** The tiers as the plan's operations so far leave the folders: new folder notes, and renamed folders. */
        fun resolverNow(): TierResolver? {
            val p = policies ?: return null
            if (createdNotes.isEmpty() && renames.isEmpty()) return resolver
            var notes = snapshot.folderNotes + createdNotes
            for ((from, to) in renames) {
                notes =
                    notes.entries.associate { (folder, note) ->
                        if (folder == from || folder.startsWith("$from/")) {
                            (to + folder.removePrefix(from)).let { it to note.copy(folder = it) }
                        } else {
                            folder to note
                        }
                    }
            }
            return TierResolver(p, notes, today())
        }

        /**
         * `encrypt` operations whose document is not of an encrypted tier yet when they come: the
         * plan's later operations may take it there (the undo of "take it out and decrypt it"
         * encrypts first and moves back after). Checked against what the whole plan leaves.
         */
        val encryptedEarly = mutableListOf<Pair<Int, String>>()

        /** Whether [doc], as the plan's operations so far leave it, is one that `encrypt` takes; else why not. */
        fun notEncryptedThere(doc: Document): String? {
            val p = policies ?: return "encryption is off"
            val filed = resolverNow() ?: return "encryption is off"
            val trash = gone ?: filed
            return when (doc.location.zone) {
                Location.Zone.VAULT ->
                    filed.resolve(doc).wanted.takeIf { !p.encrypts(it) }?.let {
                        "${doc.fileName} is $it, and policies.yaml does not allow encryption for that tier"
                    }
                Location.Zone.TRASH ->
                    if (Sealed.belongs(doc, p, filed, trash) { current[it] ?: byId[it] }) {
                        null
                    } else {
                        "${doc.fileName} is in the trash and was not in a tier that allows encryption, nor is it " +
                            "an earlier file of a document there"
                    }
                else -> "${doc.fileName} is not filed; only filed documents are encrypted"
            }
        }

        fun folderThere(path: String) =
            path in createdFolders || (path !in removedFolders && root.resolve(path).isDirectory())

        /**
         * Why the ID folder [path] cannot take [name] as its renumbered name: it must be an
         * ID folder, the new number one of its category that no folder has, as the plan's earlier
         * operations leave them, and the text after the number the same. Null when it can.
         */
        fun renumberProblem(
            path: String,
            name: String,
        ): String? {
            val place = Location.of(path)
            val parent = path.substringBeforeLast('/', "")
            val id = place.id?.takeIf { place.level == "id" } ?: return "only an ID folder gets another number"
            val after = place.category?.let { JohnnyDecimal.id(name, it) }
            return when {
                '/' in name || after == null ->
                    "\"$name\" is not an ID of ${folderName(parent)}; an ID folder keeps its category"
                after.name != id.name -> "\"$name\" changes the name after the number; renumbering keeps it"
                after.number == id.number -> "${id.code} has that number already"
                numbered(after.code, createdFolders, removedFolders) != null ->
                    "${after.code} is taken; one number names one folder"
                else -> null
            }
        }

        val check: (Int, Op) -> Unit = check@{ index, op ->
            val n = index + 1

            fun document(id: String): Document? {
                val found = current[id] ?: byId[id]
                if (found == null) reasons += "operation $n: no document with id $id"
                byId[id]?.let { original -> filesOf(original).forEach { before.getOrPut(it) { hashOrAbsent(it) } } }
                return found
            }
            when (op) {
                is Move -> {
                    val doc = document(op.doc) ?: return@check
                    val folder = op.to.trim('/')
                    val target = Location.of(folder)
                    when {
                        doc.location.zone == Location.Zone.TRASH ->
                            reasons +=
                                "operation $n: ${doc.fileName} is in the trash; restore it first"
                        // An ID folder, or back into the inbox (undoing a filing).
                        !isFilingTarget(target) ->
                            reasons +=
                                "operation $n: \"$folder\" is not an ID folder"
                        !folderThere(folder) ->
                            reasons +=
                                "operation $n: \"$folder\" does not exist"
                        else -> {
                            val moved = relocate(doc, folder, doc.fileName)
                            val (before1, after1) = tierChange(doc, moved)
                            if (before1 != null && after1 != null && looser(after1, before1)) {
                                if (client) {
                                    reasons +=
                                        "operation $n: moving ${doc.fileName} to $folder loosens its tier from $before1 to $after1"
                                } else {
                                    risks += "operation $n loosens the tier of ${doc.fileName} from $before1 to $after1"
                                }
                            }
                            effects +=
                                Effect(
                                    index,
                                    op.doc,
                                    "move ${doc.fileName}",
                                    doc.location.folder,
                                    folder,
                                    before1,
                                    after1,
                                )
                            current[op.doc] = moved
                        }
                    }
                }
                is Rename -> {
                    val doc = document(op.doc) ?: return@check
                    // An encrypted file keeps its `.age`: the name asked for is the document's own.
                    val name = nameFor(doc, op.name)
                    val problem = nameProblem(if (doc.encrypted) Document.plainName(name) else name, doc.plainName)
                    if (problem != null) {
                        reasons += "operation $n: $problem"
                    } else {
                        effects += Effect(index, op.doc, "rename", doc.fileName, name)
                        current[op.doc] = relocate(doc, doc.location.folder, name)
                    }
                }
                is SetMetadata -> {
                    val doc = document(op.doc) ?: return@check
                    val forbidden =
                        (op.set.keys + op.unset).filter { it in IDENTITY_KEYS || (client && isInboxKey(it)) }
                    if (forbidden.isNotEmpty()) {
                        reasons +=
                            "operation $n: ${forbidden.joinToString()} cannot be set by a plan"
                    }
                    val newTier = op.set["tier"]?.toYamlValue()?.toString()
                    if (newTier != null &&
                        policies?.isKnown(newTier) == false
                    ) {
                        reasons += "operation $n: unknown tier \"$newTier\""
                    }
                    val (before1, after1) =
                        if (newTier != null) {
                            tierChange(doc, doc.copy(meta = NotesMeta(doc.meta.raw + ("tier" to newTier))))
                        } else {
                            null to null
                        }
                    if (client &&
                        "tier" in op.unset
                    ) {
                        reasons += "operation $n: a client may tighten a tier, never remove one"
                    }
                    // Flags come from chiro's checks and from you; injection_suspect tightens the tier.
                    // A mirror's plan carries the check of a device's text: it may add that flag, nothing else.
                    val flagsAdded =
                        (op.set["flags"] as? kotlinx.serialization.json.JsonArray)
                            ?.map { (it as? JsonPrimitive)?.content }
                            ?.let { it.toSet() - doc.meta.flags.toSet() }
                    val mirrorFlag =
                        by.startsWith("mirror:") &&
                            "flags" !in op.unset &&
                            flagsAdded == setOf(Flags.INJECTION_SUSPECT) &&
                            (op.set["flags"] as kotlinx.serialization.json.JsonArray)
                                .map { (it as? JsonPrimitive)?.content }
                                .containsAll(doc.meta.flags)
                    if (client &&
                        "flags" in op.set.keys + op.unset &&
                        !mirrorFlag
                    ) {
                        reasons += "operation $n: a client cannot set or remove flags"
                    }
                    // That a document is no attack is your decision alone, never a check's or a client's.
                    for (key in Flags.CLEARED_KEYS.filter { it in op.set.keys + op.unset }) {
                        if (by != "user") reasons += "operation $n: only you decide that a document is no attack ($key)"
                        op.set[key]?.let { v ->
                            val hex = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                            if (hex == null || !SHA256.matches(hex)) {
                                reasons += "operation $n: $key is the SHA-256 of the document's bytes"
                            }
                        }
                    }
                    // Against the document's own tier, and against its effective one: a `tier` more open
                    // than the folder's has no effect, but a client writing one is still loosening.
                    if (client &&
                        newTier != null &&
                        policies != null &&
                        (
                            (doc.meta.tier != null && looser(newTier, doc.meta.tier!!)) ||
                                (before1 != null && looser(newTier, before1))
                        )
                    ) {
                        reasons += "operation $n: a client may tighten a tier, never loosen it"
                    }
                    val changed = (op.set.keys + op.unset).joinToString()
                    effects +=
                        Effect(
                            index,
                            op.doc,
                            "set $changed on ${doc.fileName}",
                            tierBefore = before1,
                            tierAfter = after1,
                        )
                    // What it sets counts for what follows: a tier that takes the document into the last one.
                    val raw = doc.meta.raw + op.set.mapValues { it.value.toYamlValue() } - op.unset.toSet()
                    current[op.doc] = doc.copy(meta = NotesMeta(raw))
                }
                is Trash -> {
                    val doc = document(op.doc) ?: return@check
                    if (doc.location.zone == Location.Zone.TRASH) {
                        reasons += "operation $n: ${doc.fileName} is already in the trash"
                    } else {
                        val held = resolver?.resolve(doc)?.held == true
                        if (held &&
                            client
                        ) {
                            reasons += "operation $n: ${doc.fileName} is held and cannot be trashed by a client"
                        }
                        if (held && !client) risks += "operation $n trashes ${doc.fileName}, which is held"
                        effects +=
                            Effect(index, op.doc, "move ${doc.fileName} to the trash", doc.location.folder, ".trash")
                        current[op.doc] = relocate(doc, ".trash/${today()}_${op.doc}", doc.fileName)
                    }
                }
                is Restore -> {
                    val doc = document(op.doc) ?: return@check
                    val from = doc.meta.trashedFrom?.trim('/')
                    val target = (op.to ?: from)?.trim('/')
                    val place = target?.let { Location.of(it) }
                    when {
                        doc.location.zone != Location.Zone.TRASH || from == null || target == null || place == null ->
                            reasons += "operation $n: ${doc.fileName} is not in the trash"
                        op.to != null && (place.zone != Location.Zone.VAULT || place.id == null) ->
                            reasons += "operation $n: \"$target\" is not an ID folder"
                        // An ID folder that is gone comes back first, in the same plan (see prepare); a
                        // plain folder inside it is made again, as before.
                        place.zone == Location.Zone.VAULT && place.id != null && !folderThere(idFolderOf(target)) ->
                            reasons +=
                                "operation $n: ${folderName(from)}, where ${doc.fileName} came from, is gone, and no " +
                                "category has the number ${"%02d".format(place.id.category)} now"
                        else -> {
                            val moved = relocate(doc, target, doc.fileName)
                            // Not back where it was, or its folder comes back: the tier it left with, and the one it gets.
                            val (tierBefore, tierAfter) =
                                if (target != from || idFolderOf(target) in createdFolders) {
                                    restoreTiers(doc, from, moved)
                                } else {
                                    null to null
                                }
                            if (tierBefore != null && tierAfter != null && looser(tierAfter, tierBefore)) {
                                risks += "operation $n restores ${doc.fileName} as $tierAfter; it was $tierBefore"
                            }
                            val elsewhere = " to ${folderName(target)} (it came from ${folderName(from)})"
                            val summary = "restore ${doc.fileName}" + if (target != from) elsewhere else ""
                            effects += Effect(index, op.doc, summary, ".trash", target, tierBefore, tierAfter)
                            current[op.doc] = moved
                        }
                    }
                }
                is CreateNote -> {
                    val target = Location.of(op.folder.trim('/'))
                    if (target.zone != Location.Zone.VAULT ||
                        target.id == null
                    ) {
                        reasons += "operation $n: \"${op.folder}\" is not an ID folder"
                    }
                    if (op.title.isBlank()) reasons += "operation $n: a note needs a title"
                    effects += Effect(index, op.id, "create note \"${op.title}\"", to = op.folder)
                    if (op.id != null && target.zone == Location.Zone.VAULT && target.id != null) {
                        val path = "${op.folder.trim('/')}/${sanitize("${today()} ${op.title}")}.md"
                        val meta = NotesMeta(mapOf("id" to op.id, "title" to op.title))
                        current[op.id] = Document(path, path, target, meta, Document.Kind.MARKDOWN)
                    }
                }
                is EditNote -> {
                    val doc = document(op.doc) ?: return@check
                    // A client edits only notes it can read in full; the gateway checks that.
                    effects += Effect(index, op.doc, "edit the notes of ${doc.fileName}")
                }
                is Adopt -> {
                    val zone = Location.of(op.path.substringBeforeLast('/', "")).zone
                    when {
                        client -> reasons += "operation $n: only chiro and you adopt files"
                        !root.resolve(op.path).exists() -> reasons += "operation $n: ${op.path} does not exist"
                        root.resolve("${op.path}.md").exists() ->
                            reasons +=
                                "operation $n: ${op.path} already has a notes file"
                        zone == Location.Zone.SYSTEM || zone == Location.Zone.TRASH ->
                            reasons +=
                                "operation $n: ${op.path} is not in the vault"
                        else -> {
                            before.getOrPut(op.path) { hashOrAbsent(op.path) }
                            before.getOrPut("${op.path}.md") { ABSENT }
                            current[op.id!!] =
                                Document(
                                    op.path,
                                    "${op.path}.md",
                                    Location.of(op.path.substringBeforeLast('/', "")),
                                    NotesMeta(op.set.mapValues { it.value.toYamlValue() }),
                                    Document.Kind.FILE,
                                )
                            created[op.id] = root.resolve(op.path)
                            effects +=
                                Effect(
                                    index,
                                    op.id,
                                    "start a notes file for ${op.path.substringAfterLast('/')}",
                                    to = op.path,
                                )
                        }
                    }
                }
                is ImportFile -> {
                    val source = Path.of(op.source).toAbsolutePath().normalize()
                    val folder = op.folder.trim('/')
                    when {
                        client -> reasons += "operation $n: only chiro and you import files"
                        !Files.isRegularFile(source) -> reasons += "operation $n: ${op.source} is not a file"
                        source.startsWith(root.toAbsolutePath().normalize()) ->
                            reasons +=
                                "operation $n: ${op.source} is already in the vault"
                        !isFilingTarget(Location.of(folder)) ->
                            reasons +=
                                "operation $n: \"$folder\" is not an ID folder"
                        !folderThere(folder) ->
                            reasons +=
                                "operation $n: \"$folder\" does not exist"
                        else -> {
                            nameProblem(op.name, op.name)?.let { reasons += "operation $n: $it" }
                            before.getOrPut(source.toString()) { hashOrAbsent(source.toString()) }
                            val markdown = op.name.endsWith(".md", ignoreCase = true)
                            current[op.id!!] =
                                Document(
                                    "$folder/${op.name}",
                                    if (markdown) "$folder/${op.name}" else "$folder/${op.name}.md",
                                    Location.of(folder),
                                    NotesMeta(op.set.mapValues { it.value.toYamlValue() }),
                                    if (markdown) Document.Kind.MARKDOWN else Document.Kind.FILE,
                                )
                            created[op.id] = source
                            effects +=
                                Effect(
                                    index,
                                    op.id,
                                    "import ${source.fileName} as ${op.name}",
                                    from = op.source,
                                    to = folder,
                                )
                        }
                    }
                }
                is Ocr -> {
                    val doc = document(op.doc) ?: return@check
                    val file = created[op.doc] ?: root.resolve(doc.path)
                    val base = root.toAbsolutePath().normalize()
                    val staged = op.pdf?.let { base.resolve(it).normalize() }
                    val off = OcrCheck.offBy(doc.location.folder, snapshot.folderNotes)
                    when {
                        client -> reasons += "operation $n: only chiro and you run OCR"
                        doc.encrypted ->
                            reasons +=
                                "operation $n: ${doc.fileName} is encrypted; chiro cannot read it"
                        doc.kind != Document.Kind.FILE ->
                            reasons +=
                                "operation $n: ${doc.fileName} is a Markdown document"
                        doc.location.zone == Location.Zone.TRASH ->
                            reasons +=
                                "operation $n: ${doc.fileName} is in the trash"
                        doc.meta.ocr == true -> reasons += "operation $n: ${doc.fileName} has OCR text already"
                        // A folder note with `ocr: off` holds for every path; apply checks it again.
                        off != null ->
                            reasons +=
                                "operation $n: OCR is off in $off (ocr: off), so ${doc.fileName} gets none"
                        !file.isRegularFile() || VaultScanner.sha256(file) != op.input ->
                            reasons +=
                                "operation $n: ${doc.fileName} changed since OCR read it"
                        staged != null && op.text != null ->
                            reasons +=
                                "operation $n: OCR gives a PDF or a text, not both"
                        op.flags.any { it !in Flags.ALL } ->
                            reasons +=
                                "operation $n: unknown flags ${op.flags - Flags.ALL.toSet()}"
                        staged != null -> {
                            val info = OcrCheck.pdf(file)
                            when {
                                !OcrCheck.isPdf(doc.fileName) -> reasons += "operation $n: ${doc.fileName} is not a PDF"
                                // A PDF with text, or with a signature, is never rewritten.
                                doc.meta.signed || info == null || info.signed || info.encrypted ->
                                    reasons +=
                                        "operation $n: ${doc.fileName} is signed, encrypted or unreadable; it is never rewritten"
                                info.hasText ->
                                    reasons +=
                                        "operation $n: ${doc.fileName} has a text layer; it is never rewritten"
                                !(
                                    staged.startsWith(base.resolve(OCR_STAGING)) ||
                                        staged.startsWith(base.resolve(".trash"))
                                ) ->
                                    reasons +=
                                        "operation $n: ${op.pdf} is not a file chiro made"
                                !staged.isRegularFile() -> reasons += "operation $n: ${op.pdf} does not exist"
                                else -> {
                                    before.getOrPut(op.pdf!!) { hashOrAbsent(op.pdf) }
                                    if (op.pdf.startsWith(
                                            ".trash/",
                                        )
                                    ) {
                                        before.getOrPut("${op.pdf}.md") { hashOrAbsent("${op.pdf}.md") }
                                    }
                                    effects +=
                                        Effect(
                                            index,
                                            op.doc,
                                            "OCR ${doc.fileName}: a PDF/A with a text layer replaces the scan, " +
                                                "which goes to the trash",
                                        )
                                }
                            }
                        }
                        // An image's text, or a scan's when OCRmyPDF could not make a valid PDF of it.
                        !op.text.isNullOrBlank() ->
                            if (!OcrCheck.isImage(doc.fileName) && !OcrCheck.isPdf(doc.fileName)) {
                                reasons += "operation $n: ${doc.fileName} is neither an image nor a PDF"
                            } else {
                                val stays = if (OcrCheck.isPdf(doc.fileName)) "; the PDF stays as it is" else ""
                                effects +=
                                    Effect(
                                        index,
                                        op.doc,
                                        "OCR ${doc.fileName}: ${op.text.length} characters of text into its notes file$stays",
                                    )
                            }
                        else ->
                            effects +=
                                Effect(index, op.doc, "OCR found no text in ${doc.fileName}; mark it ocr: false")
                    }
                }
                is Unocr -> {
                    val doc = document(op.doc) ?: return@check
                    val entry = op.from?.let { current[it] ?: byId[it] }
                    op.from?.let { id ->
                        byId[id]?.let { e -> filesOf(e).forEach { before.getOrPut(it) { hashOrAbsent(it) } } }
                    }
                    when {
                        client -> reasons += "operation $n: only chiro and you undo OCR"
                        // The scan would come back under the name of an encrypted file, and stay plain.
                        doc.encrypted ->
                            reasons +=
                                "operation $n: ${doc.fileName} is encrypted; chiro cannot read it, and what OCR " +
                                "added went when it was encrypted"
                        entry?.encrypted == true ->
                            reasons +=
                                "operation $n: the scan of ${doc.fileName} in the trash is encrypted; it is " +
                                "decrypted with the document"
                        doc.kind != Document.Kind.FILE ->
                            reasons +=
                                "operation $n: ${doc.fileName} is a Markdown document"
                        op.from != null && entry == null ->
                            reasons +=
                                "operation $n: the scan of ${doc.fileName} is no longer in the trash (purged or restored)"
                        entry != null && entry.location.zone != Location.Zone.TRASH ->
                            reasons +=
                                "operation $n: the scan of ${doc.fileName} is no longer in the trash (restored)"
                        entry != null && entry.meta.raw[NotesMeta.REPLACED_BY] != op.doc ->
                            reasons +=
                                "operation $n: trash entry ${op.from} does not hold an earlier file of ${doc.fileName}"
                        else ->
                            effects +=
                                Effect(
                                    index,
                                    op.doc,
                                    if (entry != null) {
                                        "undo OCR of ${doc.fileName}: the scan comes back from the trash, the PDF/A goes there"
                                    } else {
                                        "undo OCR of ${doc.fileName}"
                                    },
                                )
                    }
                }
                is Unadopt -> {
                    val doc = document(op.doc) ?: return@check
                    if (client) reasons += "operation $n: only chiro and you remove notes files"
                    if (doc.encrypted) reasons += "operation $n: ${doc.fileName} is encrypted; decrypt it first"
                    if (doc.kind !=
                        Document.Kind.FILE
                    ) {
                        reasons += "operation $n: ${doc.fileName} has no separate notes file"
                    }
                    effects += Effect(index, op.doc, "remove the notes file of ${doc.fileName}")
                }
                is PairNotes -> {
                    val data = frontmatterAt(op.notes)
                    val folder = op.to.substringBeforeLast('/', "")
                    val zones =
                        listOf(Location.of(folder).zone, Location.of(op.notes.substringBeforeLast('/', "")).zone)
                    when {
                        client -> reasons += "operation $n: only chiro and you pair notes files"
                        data == null -> reasons += "operation $n: ${op.notes} is not a notes file"
                        data["id"] != op.doc ->
                            reasons +=
                                "operation $n: ${op.notes} is not the notes file of ${op.doc}"
                        byId.containsKey(op.doc) ->
                            reasons +=
                                "operation $n: ${op.doc} is paired with a document already"
                        zones.any { it == Location.Zone.SYSTEM || it == Location.Zone.TRASH } ->
                            reasons +=
                                "operation $n: only notes files and documents outside the trash are paired"
                        !root.resolve(op.to).isRegularFile() -> reasons += "operation $n: ${op.to} does not exist"
                        root.resolve("${op.to}.md").exists() ->
                            reasons +=
                                "operation $n: ${op.to} has a notes file already"
                        VaultScanner.sha256(root.resolve(op.to)) != data["sha256"] ->
                            reasons +=
                                "operation $n: ${op.to} is not the file ${op.notes} names by its sha256"
                        else -> {
                            before.getOrPut(op.notes) { hashOrAbsent(op.notes) }
                            before.getOrPut(op.to) { hashOrAbsent(op.to) }
                            before.getOrPut("${op.to}.md") { ABSENT }
                            val name = op.to.substringAfterLast('/')
                            current[op.doc] =
                                Document(
                                    op.to,
                                    "${op.to}.md",
                                    Location.of(folder),
                                    NotesMeta(data + ("file" to name)),
                                    Document.Kind.FILE,
                                )
                            effects +=
                                Effect(
                                    index,
                                    op.doc,
                                    "pair ${op.notes.substringAfterLast('/')} with $name",
                                    from = op.notes,
                                    to = "${op.to}.md",
                                )
                        }
                    }
                }
                is NewId -> {
                    val data = frontmatterAt(op.notes)
                    when {
                        client -> reasons += "operation $n: only chiro and you give a document a new id"
                        data == null -> reasons += "operation $n: ${op.notes} has no frontmatter"
                        data["id"] != op.from -> reasons += "operation $n: ${op.notes} does not have the id ${op.from}"
                        else -> {
                            before.getOrPut(op.notes) { hashOrAbsent(op.notes) }
                            val copy = snapshot.documents.firstOrNull { it.notesPath == op.notes }
                            copy?.let { current[op.id!!] = it.copy(meta = NotesMeta(it.meta.raw + ("id" to op.id))) }
                            effects +=
                                Effect(
                                    index,
                                    op.id,
                                    "give ${(copy?.path ?: op.notes).substringAfterLast('/')}, a copy of ${op.from}, " +
                                        "an id of its own",
                                    to = copy?.path ?: op.notes,
                                )
                        }
                    }
                }
                is AcceptEdit -> {
                    val doc = document(op.doc) ?: return@check
                    when {
                        client -> reasons += "operation $n: only chiro and you accept an outside edit"
                        doc.encrypted ->
                            reasons +=
                                "operation $n: ${doc.fileName} is encrypted, so chiro cannot tell what changed in " +
                                "it; bring the file back from a backup"
                        doc.kind != Document.Kind.FILE || doc.notesPath == null ->
                            reasons +=
                                "operation $n: ${doc.fileName} has no notes file that keeps its hash"
                        hashOrAbsent(doc.path) != op.sha256 -> reasons += "operation $n: ${doc.fileName} changed again"
                        op.flags.any { it !in Flags.ALL } ->
                            reasons +=
                                "operation $n: unknown flags ${op.flags - Flags.ALL.toSet()}"
                        else -> {
                            val flags = if (op.flags.isEmpty()) "" else "; flags ${op.flags.joinToString()}"
                            effects +=
                                Effect(index, op.doc, "accept the outside edit of ${doc.fileName}$flags", to = doc.path)
                        }
                    }
                }
                is NameFolderNote -> {
                    val folder = op.folder.trim('/')
                    val name = FolderNote.fileName(folder)
                    val from = "$folder/${op.from}"
                    val data = frontmatterAt(from)
                    when {
                        client -> reasons += "operation $n: only chiro and you name folder notes"
                        folder.isEmpty() || Location.of(folder).zone != Location.Zone.VAULT ->
                            reasons +=
                                "operation $n: \"$folder\" is not a vault folder"
                        '/' in op.from || op.from.startsWith(".") || !op.from.endsWith(".md") || op.from == name ->
                            reasons +=
                                "operation $n: \"${op.from}\" is not a note under another name at the top of $folder"
                        data == null || !FolderNote.isFolderNoteFrontmatter(data) ->
                            reasons +=
                                "operation $n: $from is not a folder note"
                        // By exact name: on a case-insensitive disk, a rename that changed only case finds the old one.
                        root.resolve(folder).listDirectoryEntries().any { it.name == name } ->
                            reasons +=
                                "operation $n: $folder has a folder note already"
                        else -> {
                            before.getOrPut(from) { hashOrAbsent(from) }
                            if (!name.equals(op.from, ignoreCase = true)) before.getOrPut("$folder/$name") { ABSENT }
                            // Named, its tier counts in full: it may open the folder up again.
                            val lost = FolderNote(folder, data, lostName = op.from)
                            val (tierBefore, tierAfter) =
                                policies?.let { p ->
                                    fun tier(note: FolderNote) =
                                        TierResolver(
                                            p,
                                            snapshot.folderNotes + (folder to note),
                                            today(),
                                        ).folderTier(folder)
                                    tier(lost) to tier(lost.copy(lostName = null))
                                } ?: (null to null)
                            if (tierBefore != null && tierAfter != null && looser(tierAfter, tierBefore)) {
                                risks += "operation $n opens $folder up from $tierBefore to $tierAfter"
                            }
                            effects +=
                                Effect(
                                    index,
                                    null,
                                    "name ${op.from} the folder note of ${folder.substringAfterLast('/')}",
                                    from = from,
                                    to = "$folder/$name",
                                    tierBefore = tierBefore,
                                    tierAfter = tierAfter,
                                )
                        }
                    }
                }
                is CreateFolder -> {
                    val path = op.path.trim('/')
                    val target = Location.of(path)
                    val parent = path.substringBeforeLast('/', "")
                    val name = folderName(path)
                    val number = target.number
                    // A Johnny.Decimal number names one folder in the vault.
                    val taken = number?.let { numbered(it, createdFolders, removedFolders) }
                    when {
                        client -> reasons += "operation $n: only chiro and you create folders"
                        target.zone != Location.Zone.VAULT ->
                            reasons += "operation $n: \"$path\" is not in the vault's areas; the System area is chiro's"
                        number == null || (target.level == "area" && target.area?.canonical != true) ->
                            reasons +=
                                "operation $n: \"$name\" is no folder name chiro makes there; ${namingHint(path)}"
                        folderNameProblem(name) != null -> reasons += "operation $n: ${folderNameProblem(name)}"
                        folderThere(path) || (path !in removedFolders && root.resolve(path).exists()) ->
                            reasons +=
                                "operation $n: \"$path\" already exists"
                        parent.isNotEmpty() && !folderThere(parent) ->
                            reasons +=
                                "operation $n: ${if (target.level == "id") "category" else "area"} \"$parent\" does not exist"
                        taken != null ->
                            reasons +=
                                "operation $n: $number is ${folderName(taken)} already; one number names one folder"
                        op.tier != null && policies?.isKnown(op.tier) == false ->
                            reasons +=
                                "operation $n: unknown tier \"${op.tier}\""
                        else -> {
                            createdFolders += path
                            removedFolders -= path
                            createdNotes[path] = FolderNote(path, folderNote(op.tier))
                            // Without a tier of its own it inherits: say where that lands.
                            val tier = policies?.let { planResolver()!!.folderTier(path) }
                            if (tier != null && policies != null && looser(tier, policies.defaultTier)) {
                                val above = Location(path).chain.dropLast(1)
                                val from = above.lastOrNull { snapshot.folderNotes[it]?.tier == tier }
                                risks +=
                                    if (op.tier == null && from != null) {
                                        "operation $n creates $name, which inherits $tier from " +
                                            from.substringAfterLast('/')
                                    } else {
                                        "operation $n creates $name as $tier"
                                    }
                            }
                            effects +=
                                Effect(index, null, "create folder $name", to = path, tierAfter = tier ?: op.tier)
                        }
                    }
                }
                is RemoveFolder -> {
                    val path = op.path.trim('/')
                    val place = Location.of(path)
                    val dir = root.resolve(path)
                    val name = folderName(path)
                    when {
                        client -> reasons += "operation $n: only chiro and you remove folders"
                        // An empty area, category or ID folder; the System area is chiro's.
                        place.number == null ->
                            reasons +=
                                "operation $n: \"$name\" is not an area, a category or an ID folder; only those are deleted"
                        !folderThere(path) || path in createdFolders || !dir.isDirectory() ->
                            reasons += "operation $n: \"$path\" does not exist"
                        else -> {
                            val note = FolderNote.fileName(path)
                            val inside = { folder: String -> folder == path || folder.startsWith("$path/") }
                            // As earlier operations of this plan leave them: moved or trashed out, or moved in.
                            val documents =
                                (byId.keys + current.keys).count { id ->
                                    (current[id] ?: byId[id])?.location?.folder?.let(inside) == true
                                } + snapshot.documents.count { it.meta.id == null && inside(it.location.folder) }
                            val own =
                                snapshot.documents
                                    .filter { it.location.folder == path }
                                    .flatMap { filesOf(it) }
                                    .map { it.substringAfterLast('/') }
                                    .toSet()
                            val others =
                                dir
                                    .listDirectoryEntries()
                                    .filter { entry ->
                                        val file = entry.isRegularFile()
                                        entry.name != note &&
                                            !(file && VaultScanner.isOsMetadata(entry.name)) &&
                                            !(file && entry.name in own)
                                    }.map { if (it.isDirectory()) "${it.name}/" else it.name }
                                    .sorted()
                            // Categories in an area, ID folders in a category: deleted one by one, from below.
                            val folders =
                                others.filter {
                                    it.endsWith("/") &&
                                        Location.of("$path/${it.trimEnd('/')}").number != null
                                }
                            when {
                                documents > 0 -> {
                                    val them = if (documents == 1) "it" else "them"
                                    reasons +=
                                        "operation $n: $name still holds ${plural(documents, "document")}; " +
                                        "move $them to another folder or put $them in the trash first"
                                }
                                folders.isNotEmpty() -> {
                                    val them = if (folders.size == 1) "it" else "them"
                                    reasons +=
                                        "operation $n: $name still holds " +
                                        "${folders.joinToString { it.trimEnd('/') }}; delete $them first"
                                }
                                others.isNotEmpty() -> {
                                    val (are, them) = if (others.size == 1) "is" to "it" else "are" to "them"
                                    reasons +=
                                        "operation $n: $name holds ${others.joinToString()}, which $are no document; " +
                                        "move $them out first"
                                }
                                else -> {
                                    val notePath = "$path/$note"
                                    val hasNote = dir.resolve(note).isRegularFile()
                                    before.getOrPut(notePath) { hashOrAbsent(notePath) }
                                    removedFolders += path
                                    effects +=
                                        Effect(
                                            index,
                                            null,
                                            if (hasNote) {
                                                "delete empty folder $name; its folder note goes to the trash"
                                            } else {
                                                "delete empty folder $name"
                                            },
                                            from = path,
                                            to = if (hasNote) ".trash" else null,
                                        )
                                }
                            }
                        }
                    }
                }
                is RestoreFolder -> {
                    val path = op.path.trim('/')
                    val place = Location.of(path)
                    val parent = path.substringBeforeLast('/', "")
                    val name = folderName(path)
                    val note = op.from?.let { entry -> snapshot.trashedFolderNotes.firstOrNull { it.entry == entry } }
                    val number = place.number
                    val taken = number?.let { numbered(it, createdFolders, removedFolders) }
                    when {
                        client -> reasons += "operation $n: only chiro and you restore folders"
                        number == null ->
                            reasons += "operation $n: \"$path\" is not an area, a category or an ID folder name"
                        folderThere(path) || (path !in removedFolders && root.resolve(path).exists()) ->
                            reasons += "operation $n: \"$path\" already exists"
                        parent.isNotEmpty() && !folderThere(parent) ->
                            reasons +=
                                "operation $n: ${if (place.level == "id") "category" else "area"} \"$parent\" does not exist"
                        // A Johnny.Decimal number names one folder in the vault.
                        taken != null ->
                            reasons += "operation $n: $number is ${folderName(taken)} now; one number names one folder"
                        op.from != null && note == null ->
                            reasons += "operation $n: the folder note of $name is no longer in the trash"
                        note != null && note.number != number ->
                            reasons +=
                                "operation $n: trash entry ${op.from} holds the folder note of " +
                                folderName(note.folder)
                        else -> {
                            note?.let { before.getOrPut(it.path) { hashOrAbsent(it.path) } }
                            createdFolders += path
                            removedFolders -= path
                            note?.let {
                                createdNotes[path] =
                                    FolderNote(path, it.note.raw - NotesMeta.TRASH_KEYS.toSet())
                            }
                            val tier = policies?.let { planResolver()!!.folderTier(path) }
                            effects +=
                                Effect(
                                    index,
                                    null,
                                    if (note !=
                                        null
                                    ) {
                                        "restore folder $name with its folder note"
                                    } else {
                                        "make folder $name again"
                                    },
                                    from = note?.path,
                                    to = path,
                                    tierAfter = tier,
                                )
                        }
                    }
                }
                is RenameFolder -> {
                    val path = op.path.trim('/')
                    val place = Location.of(path)
                    val dir = root.resolve(path)
                    val old = folderName(path)
                    val parent = path.substringBeforeLast('/', "")
                    val renamed = if (parent.isEmpty()) op.name else "$parent/${op.name}"
                    val after = Location.of(renamed)
                    when {
                        client -> reasons += "operation $n: only chiro and you rename folders"
                        place.number == null ->
                            reasons += "operation $n: \"$old\" is not an area, a category or an ID folder"
                        !folderThere(path) || path in createdFolders || !dir.isDirectory() ->
                            reasons += "operation $n: \"$path\" does not exist"
                        folderNameProblem(op.name) != null -> reasons += "operation $n: ${folderNameProblem(op.name)}"
                        // Another number in the same category, the same text after it.
                        op.renumber && renumberProblem(path, op.name) != null ->
                            reasons += "operation $n: ${renumberProblem(path, op.name)}"
                        // Only the text after the number changes; the number names the folder.
                        !op.renumber &&
                            (
                                '/' in op.name ||
                                    after.number != place.number ||
                                    (after.level == "area" && after.area?.canonical != true)
                            ) ->
                            reasons +=
                                "operation $n: \"${op.name}\" is not ${place.number} and a name; a folder keeps its " +
                                "number when it is renamed"
                        op.name == old -> reasons += "operation $n: $old has that name already"
                        else -> {
                            // By exact name: on a case-insensitive disk, a rename that changes only case is no clash.
                            val clash =
                                root
                                    .resolve(parent)
                                    .listDirectoryEntries()
                                    .firstOrNull { it.name != old && it.name.equals(op.name, ignoreCase = true) }
                            val noteClash =
                                !op.name.equals(old, ignoreCase = true) &&
                                    dir.listDirectoryEntries().any {
                                        it.name.equals(
                                            "${op.name}.md",
                                            ignoreCase = true,
                                        )
                                    }
                            when {
                                clash != null -> reasons += "operation $n: \"${clash.name}\" already exists"
                                noteClash ->
                                    reasons +=
                                        "operation $n: $old holds a file named ${op.name}.md, which would become its folder note"
                                else -> renameFolder(op, n, index, path, renamed, current, before, effects, risks)
                            }
                        }
                    }
                    if (reasons.isEmpty()) {
                        createdFolders += renamed
                        removedFolders += path
                        renames += path to renamed
                    }
                }
                is Encrypt -> {
                    val doc = document(op.doc) ?: return@check
                    val zone = doc.location.zone
                    when {
                        client && !adding -> reasons += "operation $n: only chiro and you encrypt documents"
                        // Said once, however many documents the plan would have encrypted.
                        encryptionRefused != null -> if (encryptionRefused !in reasons) reasons += encryptionRefused
                        encryption == null || policies == null ->
                            reasons += "operation $n: encryption is off"
                        doc.encrypted -> reasons += "operation $n: ${doc.fileName} is encrypted already"
                        zone != Location.Zone.VAULT && zone != Location.Zone.TRASH ->
                            reasons += "operation $n: ${notEncryptedThere(doc)}"
                        else -> {
                            if (notEncryptedThere(doc) != null) encryptedEarly += n to op.doc
                            val after = encryptedForm(doc)
                            effects +=
                                Effect(
                                    index,
                                    op.doc,
                                    "encrypt ${doc.fileName}: chiro can no longer read it",
                                    doc.fileName,
                                    after.fileName,
                                )
                            current[op.doc] = after
                        }
                    }
                }
                is Decrypt -> {
                    val doc = document(op.doc) ?: return@check
                    when {
                        // The server holds no key: only the owner's browser can hand over the plain file.
                        by != "user" ->
                            reasons += "operation $n: only you decrypt a document, in the browser that holds your key"
                        !doc.encrypted -> reasons += "operation $n: ${doc.fileName} is not encrypted"
                        doc.meta.plainSha256 == null || !doc.fileName.endsWith(Document.AGE, ignoreCase = true) ->
                            reasons += "operation $n: ${doc.fileName} is not a file chiro encrypted"
                        else -> {
                            val after = plainForm(doc)
                            val now = resolverNow()
                            val filed = doc.location.zone == Location.Zone.VAULT
                            val tierBefore = now?.takeIf { filed }?.resolve(doc)?.effective
                            val tierAfter = now?.takeIf { filed }?.resolve(after)?.effective
                            decrypting +=
                                "operation $n decrypts ${after.fileName}: the file is plain on the server again" +
                                if (tierAfter != null && tierAfter != tierBefore) ", as $tierAfter" else ""
                            effects +=
                                Effect(
                                    index,
                                    op.doc,
                                    "decrypt ${doc.fileName}: the file is plain on the server again",
                                    doc.fileName,
                                    after.fileName,
                                    tierBefore,
                                    tierAfter,
                                )
                            current[op.doc] = after
                        }
                    }
                }
            }
        }
        prepared.forEachIndexed(check)
        // Encryption follows the tier: chiro adds what the plan's own operations call for.
        val added = if (reasons.isEmpty()) sealing(prepared, by, current, resolverNow()) else emptyList()
        adding = true
        added.forEachIndexed { i, op -> check(prepared.size + i, op) }
        for ((n, id) in encryptedEarly) {
            // As the file would be when the plan is through: under its own name, for the tier and the reason.
            val end =
                current[id]?.let { if (it.encrypted && it.meta.plainSha256 == null) plainForm(it) else it } ?: continue
            notEncryptedThere(end)?.let { reasons += "operation $n: $it" }
        }
        risks +=
            if (decrypting.size <= DECRYPTS_NAMED) {
                decrypting
            } else {
                listOf("${decrypting.size} operations decrypt documents: the files are plain on the server again")
            }
        if (prepared.size >= BULK) risks += "bulk change: ${prepared.size} operations"
        if (reasons.isNotEmpty()) throw PlanRejected(reasons)
        val all = prepared + added
        return Plan(Ulid.next(clock.instant()), by, clock.instant().toString(), all, before, effects, risks)
    }

    /**
     * The `encrypt` and `decrypt` chiro adds to a plan whose operations leave the documents as
     * [current]. A plain document the plan takes into a tier that allows encryption is encrypted
     * with it, while encryption is on; an encrypted one the owner's plan takes out is decrypted
     * with it. Only what the plan itself changes: a document that was in such a tier and plain before
     * stays for the owner's own plan, and one the plan names in an `encrypt` or `decrypt` is left
     * to that.
     */
    private fun sealing(
        ops: List<Op>,
        by: String,
        current: Map<String, Document>,
        now: TierResolver?,
    ): List<Op> {
        if (policies == null || now == null || resolver == null) return emptyList()
        val named = ops.mapNotNull { (it as? Encrypt)?.doc ?: (it as? Decrypt)?.doc }.toSet()
        // On, also while chiro cannot encrypt: the `encrypt` it adds then refuses the plan, with the reason.
        val expected = encryption != null || encryptionRefused != null
        val added = mutableListOf<Op>()
        for ((id, end) in current) {
            if (id in named || end.location.zone != Location.Zone.VAULT) continue
            val start = byId[id]?.takeIf { it.location.zone == Location.Zone.VAULT }
            val asked = policies.encrypts(now.resolve(end).wanted)
            if (!end.encrypted) {
                val was = start != null && !start.encrypted && policies.encrypts(resolver.resolve(start).wanted)
                if (expected && asked && !was) added += Encrypt(id)
            } else if (!asked && by == "user") {
                val was = start != null && start.encrypted && !policies.encrypts(resolver.resolve(start).wanted)
                if (!was) added += Decrypt(id)
            }
        }
        // An earlier file of a document (the scan OCR replaced) waits in the trash and holds the same
        // pages: it is encrypted with the document, and decrypted with it.
        val encrypts = (ops + added).mapNotNull { (it as? Encrypt)?.doc }.toSet()
        val decrypts = (ops + added).mapNotNull { (it as? Decrypt)?.doc }.toSet()
        for ((id, there) in byId.toSortedMap()) {
            val entry = current[id] ?: there
            if (id in named || entry.location.zone != Location.Zone.TRASH) continue
            val of = entry.meta.raw[NotesMeta.REPLACED_BY]?.toString() ?: continue
            if (of in encrypts && !entry.encrypted && expected) added += Encrypt(id)
            if (of in decrypts && entry.encrypted && by == "user") added += Decrypt(id)
        }
        return added
    }

    /** [doc] as `encrypt` leaves it: `<name>.age` with a notes file beside it, a Markdown document too. */
    private fun encryptedForm(doc: Document): Document {
        val path = doc.path + Document.AGE
        val raw =
            doc.meta.raw + mapOf("file" to path.substringAfterLast('/'), NotesMeta.ENCRYPTED to NotesMeta.ENCRYPTED_AGE)
        return doc.copy(path = path, notesPath = "$path.md", meta = NotesMeta(raw), kind = Document.Kind.FILE)
    }

    /** [doc] as `decrypt` leaves it: under its own name again, a Markdown document without a notes file. */
    private fun plainForm(doc: Document): Document {
        val path = doc.path.dropLast(doc.fileName.length) + doc.plainName
        val markdown = path.endsWith(".md", ignoreCase = true)
        val raw = doc.meta.raw - NotesMeta.ENCRYPTION_KEYS.toSet()
        return doc.copy(
            path = path,
            notesPath = if (markdown) path else "$path.md",
            meta = NotesMeta(if (markdown) raw - setOf("file", "sha256") else raw + ("file" to doc.plainName)),
            kind = if (markdown) Document.Kind.MARKDOWN else Document.Kind.FILE,
        )
    }

    /**
     * The file name a rename to [wanted] gives [doc]: an encrypted file keeps its `.age`. [wanted] may
     * have it already; the `.age` of a document that was an age file before chiro encrypted it is its own.
     */
    private fun nameFor(
        doc: Document,
        wanted: String,
    ) = if (doc.encrypted && !(wanted.endsWith(Document.AGE, ignoreCase = true) && whole(doc, wanted))) {
        wanted + Document.AGE
    } else {
        wanted
    }

    /** Whether [name], without its last `.age`, ends as [doc] did before it was encrypted. */
    private fun whole(
        doc: Document,
        name: String,
    ): Boolean {
        val own = doc.plainName.substringAfterLast('.', "")
        return Document.plainName(name).substringAfterLast('.', "").equals(own, ignoreCase = true)
    }

    // ------------------------------------------------------------------ apply

    fun apply(
        plan: Plan,
        maxAge: Duration = MAX_AGE,
    ): Applied {
        if (expired(plan, clock.instant(), maxAge)) throw ExpiredPlan(plan.id)
        changedSince(plan)?.let { throw StalePlan(it) }

        val docs = byId.toMutableMap()
        val rollback = ArrayDeque<() -> Unit>()
        val events = mutableListOf<JournalEvent>()
        val inverse = mutableListOf<Op>()
        // For each document an `edit_note` names: whether every one of them wrote the `## Notes`
        // of a notes file, which stay readable, and none a Markdown document's own text.
        val wroteNotes = mutableMapOf<String, Boolean>()
        afterApply.clear()
        try {
            for (op in plan.ops) {
                if (op is EditNote) {
                    wroteNotes.merge(op.doc, docs[op.doc]?.kind != Document.Kind.MARKDOWN) { a, b -> a && b }
                }
                val undoThis = execute(op, plan, docs, rollback, events)
                inverse.addAll(0, undoThis)
            }
        } catch (e: Exception) {
            while (rollback.isNotEmpty()) runCatching { rollback.removeLast().invoke() }
            afterApply.clear()
            throw e
        }
        // Nothing is rolled back from here on: what an operation only set aside goes for good.
        afterApply.forEach { runCatching(it) }
        afterApply.clear()
        // The undo log is a plain file in the vault: of a document this plan left encrypted it keeps
        // no text, in this plan's record or an earlier one. What a plan did stays readable; the step
        // that would put earlier text back goes.
        val sealedNow = docs.filter { (id, doc) -> doc.encrypted && byId[id]?.encrypted != true }
        // For records that do not say what their `edit_note` wrote: a file's `## Notes` stay
        // readable in its notes file anyway; a Markdown document's body does not.
        val notesOnly = sealedNow.filterValues { !it.plainName.endsWith(".md", ignoreCase = true) }.keys
        // Undoing "came in and was encrypted" is "goes to the trash", where an encrypted file
        // stays encrypted: that needs no key.
        val undoing =
            inverse.filterIndexed { i, op -> !(op is Decrypt && (inverse.getOrNull(i + 1) as? Trash)?.doc == op.doc) }
        val record =
            UndoRecord(
                ts = clock.instant().toString(),
                plan = plan.id,
                by = plan.by,
                ops = plan.ops,
                inverse = undoing,
                before = plan.before,
                notes =
                    wroteNotes
                        .takeIf { it.isNotEmpty() }
                        ?.filterValues { it }
                        ?.keys
                        ?.toList(),
            ).withoutTextOf(sealedNow.keys, notesOnly)
        return Applied(events, record, sealedNow.keys, notesOnly)
    }

    /** The first file [plan] was made against that has changed since; null when none has. */
    private fun changedSince(plan: Plan): String? {
        for ((path, hash) in plan.before) if (hashOrAbsent(path) != hash) return path
        return null
    }

    /** Whether [apply] would refuse [plan] because a file it was made against has changed since. */
    fun stale(plan: Plan): Boolean = changedSince(plan) != null

    /**
     * Whether the vault already is as [plan] would leave it: every operation's end state
     * holds, read from the snapshot. The document is in the trash for `trash` and out of it for
     * `restore`, in the folder for `move`, under the name for `rename`, has the values for
     * `set_metadata` and the text for `edit_note`. Any other operation, or a document chiro no
     * longer knows, makes it false: chiro cannot tell, so the plan stays for you.
     */
    fun done(plan: Plan): Boolean = plan.ops.isNotEmpty() && plan.ops.all { done(it) }

    private fun done(op: Op): Boolean {
        val doc = op.target?.let { byId[it] } ?: return false
        val trashed = doc.location.zone == Location.Zone.TRASH
        return when (op) {
            is Trash -> trashed
            is Restore -> !trashed
            is Move -> !trashed && doc.location.folder == op.to.trim('/')
            is Rename -> doc.fileName == nameFor(doc, op.name)
            is Encrypt -> doc.encrypted
            is Decrypt -> !doc.encrypted
            is SetMetadata ->
                op.set.all { (key, value) -> key in doc.meta.raw && doc.meta.raw[key].toJsonElement() == value } &&
                    op.unset.none { it in doc.meta.raw }
            is EditNote -> {
                val text =
                    runCatching { root.resolve(doc.notesPath ?: doc.path).readText() }.getOrNull() ?: return false
                val body = Frontmatter.parse(text)?.body ?: text
                val now = if (doc.kind == Document.Kind.MARKDOWN) body.trim() else notesSection(body).trim()
                now == op.body.trim()
            }
            else -> false
        }
    }

    /** Runs one operation; returns the operations that undo it, in the order they must run. */
    private fun execute(
        op: Op,
        plan: Plan,
        docs: MutableMap<String, Document>,
        rollback: ArrayDeque<() -> Unit>,
        events: MutableList<JournalEvent>,
    ): List<Op> {
        fun event(
            type: String,
            doc: String?,
            path: String? = null,
            from: String? = null,
            to: String? = null,
        ) {
            events +=
                JournalEvent(type = type, by = plan.by, doc = doc, path = path, from = from, to = to, plan = plan.id)
        }
        return when (op) {
            is Move -> {
                val doc = docs.getValue(op.doc)
                requireHome(op.to.trim('/'))
                val moved = moveFiles(doc, op.to.trim('/'), doc.fileName, rollback)
                docs[op.doc] = filedStamp(doc, moved, rollback)
                event(JournalEvent.DOCUMENT_MOVED, op.doc, from = doc.path, to = moved.path)
                listOfNotNull(
                    Move(op.doc, doc.location.folder),
                    Rename(op.doc, doc.fileName).takeIf {
                        moved.fileName !=
                            doc.fileName
                    },
                )
            }
            is Rename -> {
                val doc = docs.getValue(op.doc)
                val renamed = moveFiles(doc, doc.location.folder, nameFor(doc, op.name), rollback)
                docs[op.doc] = renamed
                event(JournalEvent.DOCUMENT_MOVED, op.doc, from = doc.path, to = renamed.path)
                listOf(Rename(op.doc, doc.fileName))
            }
            is SetMetadata -> {
                val doc = docs.getValue(op.doc)
                val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
                val text = notes.readText()
                val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
                val oldSet = (op.set.keys + op.unset).filter { it in data }.associateWith { data[it].toJsonElement() }
                val added = op.set.keys.filter { it !in data }
                put(data, op.set, beside = doc.kind == Document.Kind.FILE)
                op.unset.forEach { data.remove(it) }
                writeText(notes, FrontmatterWriter.write(text, data), rollback)
                docs[op.doc] = doc.copy(meta = NotesMeta(data))
                event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
                listOf(SetMetadata(op.doc, set = oldSet, unset = added))
            }
            is Trash -> {
                val doc = docs.getValue(op.doc)
                val trashed = moveFiles(doc, ".trash/${today()}_${op.doc}", doc.fileName, rollback)
                updateFrontmatter(trashed, rollback) {
                    it[NotesMeta.TRASHED_AT] = clock.instant().toString()
                    it[NotesMeta.TRASHED_FROM] = doc.location.folder
                    it[NotesMeta.TRASHED_BY] = plan.by
                    it[NotesMeta.TRASHED_PLAN] = plan.id
                }
                docs[op.doc] = trashed
                event(JournalEvent.DOCUMENT_TRASHED, op.doc, from = doc.path, to = trashed.path)
                listOf(Restore(op.doc))
            }
            is Restore -> {
                val doc = docs.getValue(op.doc)
                val from = op.to ?: doc.meta.trashedFrom ?: error("${doc.path} has no ${NotesMeta.TRASHED_FROM}")
                val trashFolder = root.resolve(doc.location.folder)
                requireHome(from.trim('/'))
                val restored = moveFiles(doc, from.trim('/'), doc.fileName, rollback)
                updateFrontmatter(restored, rollback) { data -> NotesMeta.TRASH_KEYS.forEach { data.remove(it) } }
                if (trashFolder.exists() && trashFolder.listDirectoryEntries().isEmpty()) Files.delete(trashFolder)
                docs[op.doc] = restored
                event(JournalEvent.DOCUMENT_RESTORED, op.doc, from = doc.path, to = restored.path)
                listOf(Trash(op.doc))
            }
            is CreateNote -> {
                val id = op.id ?: error("create_note without an id")
                val folder = op.folder.trim('/')
                requireHome(folder)
                val name = freeName(folder, sanitize("${today()} ${op.title}") + ".md", null)
                val now = OffsetDateTime.ofInstant(clock.instant(), zone).withNano(0)
                // An AI client's title, as its text (formatted when the plan was made): no template
                // command in the head, nothing in the heading that a note program fetches or runs.
                val client = plan.by.startsWith("client:")
                val heading = if (client) NoteText.formatted("# ${op.title}") else "# ${op.title}"
                val data =
                    linkedMapOf<String, Any?>(
                        "chiro" to 0,
                        "id" to id,
                        "title" to if (client) NoteText.inert(op.title) else op.title,
                        "date" to today().toString(),
                        "date_source" to "document",
                        "added" to now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        "source" to if (plan.byClient) plan.by else "cli",
                        "author" to plan.by,
                    )
                filedOnArrival(folder, data)
                val file = root.resolve("$folder/$name")
                writeText(file, FrontmatterWriter.write("", data) + "\n$heading\n\n${op.body.trim()}\n", rollback)
                docs[id] =
                    Document(
                        "$folder/$name",
                        "$folder/$name",
                        Location.of(folder),
                        NotesMeta(data),
                        Document.Kind.MARKDOWN,
                    )
                event(JournalEvent.DOCUMENT_ADDED, id, path = "$folder/$name")
                listOf(Trash(id))
            }
            is EditNote -> {
                val doc = docs.getValue(op.doc)
                val file = root.resolve(doc.notesPath ?: doc.path)
                val text = file.readText()
                val fm = Frontmatter.parse(text)
                val (old, updated) =
                    if (doc.kind == Document.Kind.MARKDOWN) {
                        // The body is replaced whole; the frontmatter stays as it is.
                        (fm?.body ?: text) to
                            (if (fm != null) FrontmatterWriter.write("", fm.data) + op.body else op.body)
                    } else {
                        notesSection(fm?.body ?: "") to replaceNotesSection(text, op.body)
                    }
                writeText(file, updated, rollback)
                event(
                    if (doc.kind ==
                        Document.Kind.MARKDOWN
                    ) {
                        JournalEvent.DOCUMENT_CHANGED
                    } else {
                        JournalEvent.DOCUMENT_METADATA
                    },
                    op.doc,
                    path = doc.path,
                )
                listOf(EditNote(op.doc, old))
            }
            is Adopt -> {
                val id = op.id ?: error("adopt without an id")
                val name = op.path.substringAfterLast('/')
                val folder = op.path.substringBeforeLast('/', "")
                val now = OffsetDateTime.ofInstant(clock.instant(), zone).withNano(0)
                val data =
                    linkedMapOf<String, Any?>(
                        "chiro" to 0,
                        "id" to id,
                        "file" to name,
                        "sha256" to VaultScanner.sha256(root.resolve(op.path)),
                        "title" to NoteText.inert(name.substringBeforeLast('.')),
                        "date" to today().toString(),
                        "date_source" to "received",
                        "added" to now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        "source" to "upload",
                    )
                filedOnArrival(folder, data)
                put(data, op.set, beside = true)
                writeText(
                    root.resolve("${op.path}.md"),
                    FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n",
                    rollback,
                )
                docs[id] = Document(op.path, "${op.path}.md", Location.of(folder), NotesMeta(data), Document.Kind.FILE)
                event(JournalEvent.DOCUMENT_ADDED, id, path = op.path)
                listOf(Unadopt(id))
            }
            is ImportFile -> {
                val id = op.id ?: error("import without an id")
                val folder = op.folder.trim('/')
                requireHome(folder)
                // A Markdown file becomes a Markdown document: no notes file, its frontmatter in the copy.
                val markdown = op.name.endsWith(".md", ignoreCase = true)
                val name = freeName(folder, op.name, null, markdown)
                val path = "$folder/$name"
                val target = root.resolve(path)
                val data = linkedMapOf<String, Any?>("chiro" to 0, "id" to id)
                if (!markdown) {
                    target.parent.createDirectories()
                    Files.copy(Path.of(op.source), target)
                    rollback.addLast { Files.deleteIfExists(target) }
                    data["file"] = name
                    data["sha256"] = VaultScanner.sha256(target)
                }
                val now = OffsetDateTime.ofInstant(clock.instant(), zone).withNano(0)
                data["title"] = name.substringBeforeLast('.').let { if (markdown) it else NoteText.inert(it) }
                data["date"] = today().toString()
                data["date_source"] = "received"
                data["added"] = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                filedOnArrival(folder, data)
                data["source"] = "import"
                put(data, op.set, beside = !markdown)
                if (markdown) {
                    writeText(target, FrontmatterWriter.write(Path.of(op.source).readText(), data), rollback)
                } else {
                    writeText(
                        root.resolve("$path.md"),
                        FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n",
                        rollback,
                    )
                }
                docs[id] =
                    Document(
                        path,
                        if (markdown) path else "$path.md",
                        Location.of(folder),
                        NotesMeta(data),
                        if (markdown) Document.Kind.MARKDOWN else Document.Kind.FILE,
                    )
                event(JournalEvent.DOCUMENT_ADDED, id, path = path)
                listOf(Trash(id))
            }
            is Ocr -> {
                val doc = docs.getValue(op.doc)
                // A folder note may have said `ocr: off` since the plan was made.
                OcrCheck.offBy(doc.location.folder, snapshot.folderNotes)?.let {
                    throw PlanRejected(listOf("OCR is off in $it (ocr: off), so ${doc.fileName} gets none"))
                }
                val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
                val text = notes.readText()
                val fm = Frontmatter.parse(text)
                val data = LinkedHashMap(fm?.data ?: emptyMap())
                val had = OCR_KEYS.filter { it in data }.associateWith { data[it].toJsonElement() }
                val found = op.text?.takeIf { it.isNotBlank() }
                var updated = text
                var from: String? = null
                when {
                    op.pdf != null -> {
                        // The scan goes to the trash as an entry of its own; the PDF/A takes its place.
                        val trashed =
                            trashVersion(doc, op.trash ?: error("ocr without a trash id"), data, text, plan, rollback)
                        takeFile(op.pdf, doc.path, rollback)
                        val file = root.resolve(doc.path)
                        data["sha256"] = VaultScanner.sha256(file)
                        data["ocr"] = true
                        OcrCheck.pdf(file)?.pages?.let { data["pages"] = it }
                        // The OCR'd file's own check; flags only ever get added.
                        val flags = Flags.union(NotesMeta(data).flags, op.flags)
                        if (flags.isNotEmpty()) data["flags"] = flags
                        from = op.trash
                        event(JournalEvent.DOCUMENT_TRASHED, op.trash, from = doc.path, to = trashed)
                        events +=
                            JournalEvent(
                                type = JournalEvent.DOCUMENT_CHANGED,
                                by = plan.by,
                                doc = op.doc,
                                path = doc.path,
                                sha256 = data["sha256"] as String,
                                plan = plan.id,
                            )
                    }
                    found != null -> {
                        updated = OcrText.set(text, found)
                        data["ocr"] = true
                        // The text's own check: a client reads it, so it may carry injection_suspect.
                        val flags = Flags.union(NotesMeta(data).flags, op.flags)
                        if (flags.isNotEmpty()) data["flags"] = flags
                        event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
                    }
                    else -> {
                        data["ocr"] = false
                        event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
                    }
                }
                writeText(notes, FrontmatterWriter.write(updated, data), rollback)
                docs[op.doc] = doc.copy(meta = NotesMeta(data))
                listOf(
                    Unocr(
                        op.doc,
                        from = from,
                        set = had,
                        unset = OCR_KEYS.filter { it !in had && it in data },
                        text = if (found != null) OcrText.of(fm?.body ?: "") ?: "" else null,
                    ),
                )
            }
            is Unocr -> {
                val doc = docs.getValue(op.doc)
                val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
                val text = notes.readText()
                val fm = Frontmatter.parse(text)
                val data = LinkedHashMap(fm?.data ?: emptyMap())
                val keys = op.set.keys + op.unset
                val had = keys.filter { it in data }.associateWith { data[it].toJsonElement() }
                var redo: String? = null
                if (op.from != null) {
                    val entry = docs.getValue(op.from)
                    // The OCR'd file goes to the trash as an entry of its own; the scan comes back.
                    redo = trashVersion(doc, op.trash ?: error("unocr without a trash id"), data, text, plan, rollback)
                    takeFile(entry.path, doc.path, rollback)
                    docs.remove(op.from)
                    data["sha256"] = VaultScanner.sha256(root.resolve(doc.path))
                    event(JournalEvent.DOCUMENT_TRASHED, op.trash, from = doc.path, to = redo)
                    event(JournalEvent.DOCUMENT_RESTORED, op.from, from = entry.path, to = doc.path)
                }
                put(data, op.set, beside = true)
                op.unset.forEach { data.remove(it) }
                val removed = if (op.text != null) OcrText.of(fm?.body ?: "") else null
                val updated =
                    when {
                        op.text == null -> text
                        op.text.isEmpty() -> OcrText.remove(text)
                        else -> OcrText.set(text, op.text)
                    }
                writeText(notes, FrontmatterWriter.write(updated, data), rollback)
                docs[op.doc] = doc.copy(meta = NotesMeta(data))
                event(
                    if (op.from != null) JournalEvent.DOCUMENT_CHANGED else JournalEvent.DOCUMENT_METADATA,
                    op.doc,
                    path = doc.path,
                )
                listOf(
                    Ocr(
                        op.doc,
                        input = VaultScanner.sha256(root.resolve(doc.path)),
                        pdf = redo,
                        text = removed,
                    ),
                )
            }
            is Unadopt -> {
                val doc = docs.getValue(op.doc)
                val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
                val data = Frontmatter.parse(notes.readText())?.data ?: emptyMap()
                val text = notes.readText()
                Files.delete(notes)
                rollback.addLast { notes.writeText(text) }
                docs.remove(op.doc)
                event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
                val keep = data.filterKeys { it !in setOf("chiro", "id", "file", "sha256") }
                listOf(Adopt(doc.path, keep.mapValues { it.value.toJsonElement() }, op.doc))
            }
            is PairNotes -> {
                // The notes file goes beside its document and names it again, in `file:` and in the embed.
                val source = root.resolve(op.notes)
                val text = source.readText()
                val name = op.to.substringAfterLast('/')
                val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
                val old = data["file"]?.toString()
                data["file"] = name
                val written = FrontmatterWriter.write(text, data)
                val updated = old?.let { written.replace("![[$it]]", "![[$name]]") } ?: written
                writeText(root.resolve("${op.to}.md"), updated, rollback)
                Files.delete(source)
                rollback.addLast { source.writeText(text) }
                docs[op.doc] =
                    Document(
                        op.to,
                        "${op.to}.md",
                        Location.of(op.to.substringBeforeLast('/', "")),
                        NotesMeta(data),
                        Document.Kind.FILE,
                    )
                event(JournalEvent.DOCUMENT_MOVED, op.doc, from = op.notes.removeSuffix(".md"), to = op.to)
                emptyList()
            }
            is NewId -> {
                val id = op.id ?: error("new_id without an id")
                val file = root.resolve(op.notes)
                val text = file.readText()
                val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
                data["id"] = id
                writeText(file, FrontmatterWriter.write(text, data), rollback)
                val copy = snapshot.documents.firstOrNull { it.notesPath == op.notes }
                copy?.let { docs[id] = it.copy(meta = NotesMeta(data)) }
                event(JournalEvent.DOCUMENT_METADATA, id, path = copy?.path ?: op.notes)
                emptyList()
            }
            is AcceptEdit -> {
                val doc = docs.getValue(op.doc)
                val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
                val text = notes.readText()
                val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
                data["sha256"] = op.sha256
                // The new bytes' own check; flags only ever get added.
                val flags = Flags.union(NotesMeta(data).flags, op.flags)
                if (flags.isNotEmpty()) data["flags"] = flags
                op.pages?.let { data["pages"] = it }
                writeText(notes, FrontmatterWriter.write(text, data), rollback)
                docs[op.doc] = doc.copy(meta = NotesMeta(data))
                event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
                emptyList()
            }
            is NameFolderNote -> {
                val folder = op.folder.trim('/')
                val from = "$folder/${op.from}"
                val to = "$folder/${FolderNote.fileName(folder)}"
                root.resolve(from).moveTo(root.resolve(to))
                rollback.addLast { root.resolve(to).moveTo(root.resolve(from)) }
                event(JournalEvent.FOLDER_NOTE, null, path = folder, from = from, to = to)
                emptyList()
            }
            is CreateFolder -> {
                val path = op.path.trim('/')
                val dir = root.resolve(path)
                val name = path.substringAfterLast('/')
                // Made since the plan was: its note would be written over.
                if (dir.exists()) throw PlanRejected(listOf("$name exists already; plan again"))
                dir.createDirectories()
                rollback.addLast { dir.toFile().deleteRecursively() }
                writeText(
                    dir.resolve("$name.md"),
                    FrontmatterWriter.write("", folderNote(op.tier)) + "# $name\n",
                    rollback,
                )
                event(JournalEvent.FOLDER_CREATED, null, path = path)
                listOf(RemoveFolder(path))
            }
            is RemoveFolder -> {
                val path = op.path.trim('/')
                val dir = root.resolve(path)
                val name = folderName(path)
                val noteFile = dir.resolve(FolderNote.fileName(path))
                // A document may have come in since the plan was made; the drift check sees only the note.
                val entries = dir.listDirectoryEntries()
                val left =
                    entries.filter {
                        it.name != noteFile.name && !(it.isRegularFile() && VaultScanner.isOsMetadata(it.name))
                    }
                if (left.isNotEmpty()) {
                    throw PlanRejected(listOf("$name is no longer empty: ${left.joinToString { it.name }}"))
                }
                // What the operating system wrote there is no one's data.
                for (file in entries.filter { it.name != noteFile.name }) {
                    val bytes = Files.readAllBytes(file)
                    Files.delete(file)
                    rollback.addLast { Files.write(file, bytes) }
                }
                var trashed: String? = null
                if (noteFile.isRegularFile()) {
                    val entry = op.trash ?: error("remove_folder without a trash id")
                    val folder = root.resolve(".trash/${today()}_$entry")
                    folder.createDirectories()
                    rollback.addLast {
                        if (folder.exists() &&
                            folder.listDirectoryEntries().isEmpty()
                        ) {
                            Files.delete(folder)
                        }
                    }
                    val text = noteFile.readText()
                    val keys =
                        linkedMapOf(
                            NotesMeta.TRASHED_AT to clock.instant().toString(),
                            NotesMeta.TRASHED_FROM to path,
                            NotesMeta.TRASHED_BY to plan.by,
                            NotesMeta.TRASHED_PLAN to plan.id,
                        )
                    trashed = ".trash/${today()}_$entry/${noteFile.name}"
                    writeText(root.resolve(trashed), FolderNoteText.withTrashKeys(text, keys), rollback)
                    Files.delete(noteFile)
                    rollback.addLast { noteFile.writeText(text) }
                }
                Files.delete(dir)
                rollback.addLast { dir.createDirectories() }
                event(JournalEvent.FOLDER_REMOVED, null, path = path, to = trashed)
                listOf(RestoreFolder(path, op.trash.takeIf { trashed != null }))
            }
            is RestoreFolder -> {
                val path = op.path.trim('/')
                val dir = root.resolve(path)
                dir.createDirectories()
                rollback.addLast { if (dir.exists() && dir.listDirectoryEntries().isEmpty()) Files.delete(dir) }
                val note = op.from?.let { entry -> snapshot.trashedFolderNotes.first { it.entry == entry } }
                if (note != null) {
                    val source = root.resolve(note.path)
                    val text = source.readText()
                    writeText(dir.resolve(FolderNote.fileName(path)), FolderNoteText.withoutTrashKeys(text), rollback)
                    Files.delete(source)
                    rollback.addLast { source.writeText(text) }
                    val entry = source.parent
                    if (entry.listDirectoryEntries().isEmpty()) {
                        Files.delete(entry)
                        rollback.addLast { entry.createDirectories() }
                    }
                }
                event(JournalEvent.FOLDER_CREATED, null, path = path, from = note?.path)
                listOf(RemoveFolder(path))
            }
            is RenameFolder -> {
                val path = op.path.trim('/')
                val parent = path.substringBeforeLast('/', "")
                val old = folderName(path)
                val renamed = if (parent.isEmpty()) op.name else "$parent/${op.name}"
                val source = root.resolve(path)
                val target = root.resolve(renamed)
                // The drift check sees the folder notes only: the folder itself may be gone, or the name taken, since.
                if (!source.isDirectory() || source.parent.listDirectoryEntries().none { it.name == old }) {
                    throw PlanRejected(listOf("$old is no longer there; plan again"))
                }
                if (source.parent.listDirectoryEntries().any {
                        it.name != old &&
                            it.name.equals(op.name, ignoreCase = true)
                    }
                ) {
                    throw PlanRejected(listOf("${op.name} exists already; plan again"))
                }
                moveEntry(source, target, rollback)
                // Its folder note follows by exact name, and its first heading when that is the old name.
                if (target.listDirectoryEntries().any { it.name == "$old.md" }) {
                    val note = target.resolve("${op.name}.md")
                    moveEntry(target.resolve("$old.md"), note, rollback)
                    val text = note.readText()
                    val retitled = FolderNoteText.withHeading(text, old, op.name)
                    if (retitled != text) writeText(note, retitled, rollback)
                }
                event(JournalEvent.FOLDER_MOVED, null, from = path, to = renamed)
                val inside = { folder: String -> folder == path || folder.startsWith("$path/") }
                for ((id, doc) in docs.entries.toList().sortedBy { it.value.path }) {
                    if (doc.location.zone != Location.Zone.VAULT || !inside(doc.location.folder)) continue
                    val moved = relocate(doc, renamed + doc.location.folder.removePrefix(path), doc.fileName)
                    docs[id] = moved
                    event(JournalEvent.DOCUMENT_MOVED, id, from = doc.path, to = moved.path)
                }
                listOf(RenameFolder(renamed, old, op.renumber))
            }
            is Encrypt -> {
                val doc = docs.getValue(op.doc)
                val encrypted = encryptFiles(doc, plan, rollback)
                docs[op.doc] = encrypted
                events +=
                    JournalEvent(
                        type = JournalEvent.DOCUMENT_ENCRYPTED,
                        by = plan.by,
                        doc = op.doc,
                        from = doc.path,
                        to = encrypted.path,
                        sha256 = encrypted.meta.sha256,
                        plan = plan.id,
                    )
                listOf(Decrypt(op.doc))
            }
            is Decrypt -> {
                val doc = docs.getValue(op.doc)
                val plain = decryptFiles(doc, plan, rollback)
                docs[op.doc] = plain
                events +=
                    JournalEvent(
                        type = JournalEvent.DOCUMENT_DECRYPTED,
                        by = plan.by,
                        doc = op.doc,
                        from = doc.path,
                        to = plain.path,
                        sha256 = plain.meta.sha256,
                        plan = plan.id,
                    )
                listOf(Encrypt(op.doc))
            }
        }
    }

    /**
     * Encrypts [doc]'s file to the vault's public key and gives it the notes file of an encrypted
     * document: `file` and the embed name `<name>.age`, `sha256` is the encrypted file's,
     * `plain_sha256` the hash it had, and the text chiro read from it (`## Extracted text`, `ocr`)
     * goes. A Markdown document gets a notes file with its frontmatter. The plain file waits in
     * `.chiro/` until every operation of the plan went through, then it is deleted, with what the
     * cache held of its content.
     */
    private fun encryptFiles(
        doc: Document,
        plan: Plan,
        rollback: ArrayDeque<() -> Unit>,
    ): Document {
        encryptionRefused?.let { throw PlanRejected(listOf(it)) }
        val settings = encryption ?: throw PlanRejected(listOf("encryption is off; ${doc.fileName} stays as it is"))
        if (doc.encrypted) throw PlanRejected(listOf("${doc.fileName} is encrypted already"))
        val id = doc.meta.id ?: error("${doc.path} has no id")
        val after = encryptedForm(doc)
        val source = root.resolve(doc.path)
        val target = root.resolve(after.path)
        val notes = root.resolve(after.notesPath!!)
        if (target.exists() ||
            notes.exists()
        ) {
            throw PlanRejected(listOf("${after.fileName} exists already; plan again"))
        }
        val plain = VaultScanner.sha256(source)
        // Found while the file can still be read: some of it is kept by the hash of its text.
        val traces = Traces.of(root, doc, plain, sentTexts)
        val held = root.resolve(ENCRYPT_STAGING).resolve(plan.id).resolve(id)
        var oldNotesText: Pair<Path, String>? = null
        var aside = false
        // One step back, in this order: the plain file first. Should it not come back, the step
        // stops there and the document stays encrypted and whole; nothing of it is deleted.
        rollback.addLast {
            if (aside) held.moveTo(source)
            oldNotesText?.let { (file, text) -> file.writeText(text) }
            notes.deleteIfExists()
            target.deleteIfExists()
            emptied(held)
        }
        AgeFile.encrypt(source, target, settings.recipient)

        val name = after.fileName
        val oldNotes =
            if (doc.kind ==
                Document.Kind.FILE
            ) {
                root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
            } else {
                null
            }
        val oldText = oldNotes?.readText()
        val data = LinkedHashMap(Frontmatter.parse(oldText ?: source.readText())?.data ?: emptyMap())
        data["file"] = name
        data["sha256"] = VaultScanner.sha256(target)
        data[NotesMeta.ENCRYPTED] = NotesMeta.ENCRYPTED_AGE
        data[NotesMeta.PLAIN_SHA256] = plain
        data.remove("ocr")
        val text =
            if (oldText == null) {
                FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n"
            } else {
                FrontmatterWriter.write(OcrText.remove(oldText), data).replace("![[${doc.fileName}]]", "![[$name]]")
            }
        // On the disk before the plain file and its notes go: a power cut must not leave the encrypted
        // file with an empty notes file and nothing to write it from. The folder's names go with it,
        // the encrypted file's too.
        DurableFile.create(notes, text)
        if (oldNotes != null && oldText != null) {
            Files.delete(oldNotes)
            oldNotesText = oldNotes to oldText
        }
        held.parent.createDirectories()
        source.moveTo(held)
        aside = true
        afterApply += {
            held.deleteIfExists()
            emptied(held)
            traces.remove()
        }
        return after.copy(meta = NotesMeta(data))
    }

    /** Removes the plan's folder that held [held], then chiro's working folder itself, once nothing waits in them. */
    private fun emptied(held: Path) {
        runCatching {
            generateSequence(held.parent) { it.parent }
                .take(2)
                .takeWhile { it.isDirectory() && it.listDirectoryEntries().isEmpty() }
                .forEach { Files.delete(it) }
        }
    }

    /**
     * Puts the plain file of [doc] back in place of the encrypted one. The server cannot decrypt:
     * the owner's browser did, and left the file in `.chiro/decrypt/<plan>/<document>`. It is
     * taken only when its SHA-256 is the `plain_sha256` the notes file kept, so nothing but the
     * document's own bytes comes back under its name. A Markdown document gets its frontmatter
     * back as the notes file has it now, and what was written under `## Notes` meanwhile.
     */
    private fun decryptFiles(
        doc: Document,
        plan: Plan,
        rollback: ArrayDeque<() -> Unit>,
    ): Document {
        val id = doc.meta.id ?: error("${doc.path} has no id")
        val expected = doc.meta.plainSha256
        val staged = root.resolve(DECRYPT_STAGING).resolve(plan.id).resolve(id)
        if (!doc.encrypted ||
            expected == null
        ) {
            throw PlanRejected(listOf("${doc.fileName} is not a file chiro encrypted"))
        }
        if (!staged.isRegularFile() || VaultScanner.sha256(staged) != expected) {
            throw PlanRejected(
                listOf(
                    "${doc.fileName} is encrypted and the server has no key for it: apply this plan in the web " +
                        "app, where your passkey or recovery key decrypts it",
                ),
            )
        }
        val after = plainForm(doc)
        val target = root.resolve(after.path)
        val oldNotes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
        val notes = root.resolve(after.notesPath!!)
        if (target.exists() ||
            notes.exists()
        ) {
            throw PlanRejected(listOf("${after.fileName} exists already; plan again"))
        }
        val oldText = oldNotes.readText()
        val fm = Frontmatter.parse(oldText)
        val data = LinkedHashMap(fm?.data ?: emptyMap())
        NotesMeta.ENCRYPTION_KEYS.forEach { data.remove(it) }
        val markdown = after.kind == Document.Kind.MARKDOWN
        val cipher = root.resolve(doc.path)
        val gone = staged.resolveSibling("$id${Document.AGE}")
        var notesGone = false
        var aside = false
        var placed = false
        // One step back, in this order: the encrypted file first. Should it not come back, the
        // step stops there and the document stays decrypted and whole; nothing of it is deleted.
        rollback.addLast {
            if (aside) gone.moveTo(cipher)
            if (notesGone) oldNotes.writeText(oldText)
            if (markdown) {
                target.deleteIfExists()
            } else {
                notes.deleteIfExists()
                if (placed) target.moveTo(staged)
            }
        }
        if (markdown) {
            data.remove("file")
            data.remove("sha256")
            val plain = staged.readText()
            val body = Frontmatter.parse(plain)?.body ?: plain
            val own = notesSection(fm?.body ?: "").trim()
            val added = if (own.isEmpty()) "" else (if (body.endsWith("\n")) "" else "\n") + "\n## Notes\n$own\n"
            DurableFile.create(target, FrontmatterWriter.write("", data) + body + added)
        } else {
            staged.moveTo(target)
            placed = true
            // On the disk before the encrypted file goes: the server cannot make these bytes again.
            DurableFile.settle(target)
            data["file"] = after.fileName
            data["sha256"] = expected
            val text = FrontmatterWriter.write(oldText, data).replace("![[${doc.fileName}]]", "![[${after.fileName}]]")
            DurableFile.create(notes, text)
        }
        Files.delete(oldNotes)
        notesGone = true
        // The encrypted file waits beside the staged one until the plan is through.
        cipher.moveTo(gone)
        aside = true
        afterApply += {
            gone.deleteIfExists()
            staged.deleteIfExists()
        }
        return after.copy(meta = NotesMeta(data))
    }

    /**
     * Renames [from] to [to], a file or folder in the same folder. A change of case only goes by a
     * hidden name in between: on a case-insensitive disk the two names are the same file, and a
     * plain move would leave the old one.
     */
    private fun moveEntry(
        from: Path,
        to: Path,
        rollback: ArrayDeque<() -> Unit>,
    ) {
        fun move(
            a: Path,
            b: Path,
        ) {
            if (a.name != b.name && a.name.equals(b.name, ignoreCase = true)) {
                val step = a.resolveSibling(".chiro-rename-${Ulid.next(clock.instant())}")
                a.moveTo(step)
                step.moveTo(b)
            } else {
                a.moveTo(b)
            }
        }
        move(from, to)
        rollback.addLast { move(to, from) }
    }

    /** What renaming [path] to [renamed] does: its effect, what it is planned against, a looser tier. */
    private fun renameFolder(
        op: RenameFolder,
        n: Int,
        index: Int,
        path: String,
        renamed: String,
        current: MutableMap<String, Document>,
        before: MutableMap<String, String>,
        effects: MutableList<Effect>,
        risks: MutableList<String>,
    ) {
        val old = folderName(path)
        val inside = { folder: String -> folder == path || folder.startsWith("$path/") }

        fun moved(folder: String) = renamed + folder.removePrefix(path)

        // Its folder note under the old name and none under the new one, and the notes below, whose tiers
        // it was planned with. Not the documents: whatever they hold, they move with the folder.
        before.getOrPut("$path/$old.md") { hashOrAbsent("$path/$old.md") }
        if (!op.name.equals(old, ignoreCase = true)) before.getOrPut("$renamed/${op.name}.md") { ABSENT }
        snapshot.folderNotes.values
            .filter { inside(it.folder) }
            .forEach { before.getOrPut(it.path) { hashOrAbsent(it.path) } }

        val documents =
            (byId.keys + current.keys).mapNotNull { id ->
                (current[id] ?: byId[id])
                    ?.takeIf { it.location.zone == Location.Zone.VAULT && inside(it.location.folder) }
                    ?.let { id to it }
            }
        val unnamed = snapshot.documents.count { it.meta.id == null && inside(it.location.folder) }
        // The folder notes keep their settings; a rule that matches on the path may not match the new one.
        val resolverBefore = planResolver()
        val resolverAfter =
            policies?.let { p ->
                val notes =
                    (snapshot.folderNotes + createdNotes).entries.associate { (folder, note) ->
                        if (inside(folder)) moved(folder) to note.copy(folder = moved(folder)) else folder to note
                    }
                TierResolver(p, notes, today())
            }
        val loosened = mutableListOf<Triple<Document, String, String>>()
        for ((id, doc) in documents) {
            val after = relocate(doc, moved(doc.location.folder), doc.fileName)
            current[id] = after
            if (resolverBefore != null && resolverAfter != null) {
                val tierBefore = resolverBefore.resolve(doc).effective
                val tierAfter = resolverAfter.resolve(after).effective
                if (looser(tierAfter, tierBefore)) loosened += Triple(doc, tierBefore, tierAfter)
            }
        }
        loosened.firstOrNull()?.let { (doc, tierBefore, tierAfter) ->
            risks +=
                if (loosened.size == 1) {
                    "operation $n loosens the tier of ${doc.fileName} from $tierBefore to $tierAfter: " +
                        "a rule no longer matches its path"
                } else {
                    "operation $n loosens the tier of ${loosened.size} documents below ${op.name}, " +
                        "${doc.fileName} from $tierBefore to $tierAfter among them: rules no longer match their path"
                }
        }
        val count = documents.size + unnamed
        val with =
            when (count) {
                0 -> ""
                1 -> "; the document below it moves with it"
                else -> "; the $count documents below it move with it"
            }
        val verb =
            if (op.renumber) {
                "renumber folder $old to ${Location.of(renamed).number}"
            } else {
                "rename folder $old to ${op.name}"
            }
        effects += Effect(index, null, "$verb$with", from = path, to = renamed)
    }

    // ------------------------------------------------------------------ folders

    /**
     * [ops] with the ids chiro gives when a plan is made, and the folders they name found by their
     * Johnny.Decimal number when the path is gone: a `restore` goes to the folder
     * that has its number now, else after the operations that bring its folders back; a `move`,
     * `rename_folder` or `restore_folder` (an undo made before a folder was renamed) to the folder that
     * has the number now.
     */
    private fun prepare(ops: List<Op>): List<Op> {
        val made = mutableSetOf<String>()
        val gone = mutableSetOf<String>()
        val prepared = mutableListOf<Op>()
        for (op in ops) {
            val minted =
                when {
                    op is CreateNote && op.id == null -> op.copy(id = Ulid.next(clock.instant()))
                    op is Adopt && op.id == null -> op.copy(id = Ulid.next(clock.instant()))
                    op is ImportFile && op.id == null -> op.copy(id = Ulid.next(clock.instant()))
                    op is NewId && op.id == null -> op.copy(id = Ulid.next(clock.instant()))
                    op is Ocr && op.pdf != null && op.trash == null -> op.copy(trash = Ulid.next(clock.instant()))
                    op is Unocr && op.from != null && op.trash == null -> op.copy(trash = Ulid.next(clock.instant()))
                    op is RemoveFolder && op.trash == null -> op.copy(trash = Ulid.next(clock.instant()))
                    // Under the folder that has its parent's number now, when its own was renamed.
                    op is RestoreFolder ->
                        underParent(op.path.trim('/'), made, gone).let { if (it == op.path) op else op.copy(path = it) }
                    op is Move -> byNumber(op.to.trim('/'), made, gone)?.let { op.copy(to = it) } ?: op
                    op is RenameFolder ->
                        op.path.trim('/').let { path ->
                            if (there(path, made, gone)) {
                                op
                            } else {
                                val place = Location.of(path)
                                (if (place.level == "id") idFolderNow(path, made, gone) else null)
                                    ?.let { op.copy(path = it) }
                                    ?: place.number
                                        ?.let { numbered(it, made, gone) }
                                        ?.let { op.copy(path = it) }
                                    ?: op
                            }
                        }
                    else -> op
                }
            when (minted) {
                is CreateFolder ->
                    minted.path.trim('/').let {
                        made += it
                        gone -= it
                    }
                is RestoreFolder ->
                    minted.path.trim('/').let {
                        made += it
                        gone -= it
                    }
                is RemoveFolder ->
                    minted.path.trim('/').let {
                        gone += it
                        made -= it
                    }
                is RenameFolder ->
                    minted.path.trim('/').let {
                        val parent = it.substringBeforeLast('/', "")
                        gone += it
                        made += if (parent.isEmpty()) minted.name else "$parent/${minted.name}"
                    }
                is Restore ->
                    if (minted.to == null) {
                        prepared += restoreWithFolder(minted, made, gone)
                        continue
                    }
                else -> Unit
            }
            prepared += minted
        }
        return prepared
    }

    /**
     * [op], or the operations that bring its folders back and [op] after it. Its ID
     * folder comes back from the trash with its note, else is made without a tier, which inherits; a
     * category or area that is gone too comes back from the trash first, and without its note there
     * the restore is refused.
     */
    private fun restoreWithFolder(
        op: Restore,
        made: MutableSet<String>,
        gone: Set<String>,
    ): List<Op> {
        val doc = byId[op.doc]?.takeIf { it.location.zone == Location.Zone.TRASH } ?: return listOf(op)
        val from = doc.meta.trashedFrom?.trim('/') ?: return listOf(op)
        val id = Location.of(from).id?.takeIf { Location.of(from).zone == Location.Zone.VAULT } ?: return listOf(op)
        // The ID folder decides; a plain folder inside it (`42.01 …/Scans`) is made again as before.
        val home = idFolderOf(from)
        val inside = from.removePrefix(home)
        if (there(home, made, gone)) return listOf(op)
        idFolderNow(home, made, gone)?.let { return listOf(op.copy(to = it + inside)) }
        // From the top, each level that is gone, under the folder that has the number above it now.
        val bring = mutableListOf<Op>()
        var parent = ""
        for (folder in Location.of(home).chain) {
            val number = Location.of(folder).number ?: return listOf(op)
            val now = numbered(number, made, gone)
            if (now != null) {
                parent = now
                continue
            }
            val note =
                snapshot.trashedFolderNotes
                    .filter { it.number == number }
                    .sortedWith(compareBy({ it.folder == folder }, { it.trashedAt }))
                    .lastOrNull()
            // An area or category without its note in the trash: propose says no category has the number.
            if (note == null && folder != home) return listOf(op)
            val path = (if (parent.isEmpty()) "" else "$parent/") + folderName(note?.folder ?: folder)
            made += path
            bring += note?.let { RestoreFolder(path, it.entry) } ?: CreateFolder(path, tier = null)
            parent = path
        }
        return bring + op.copy(to = (parent + inside).takeIf { it != from })
    }

    /** The ID folder [path] is in, or is: its first three segments. */
    private fun idFolderOf(path: String) = path.split('/').take(3).joinToString("/")

    /** Whether folder [path] is there, as earlier operations of the plan being prepared leave it. */
    private fun there(
        path: String,
        made: Set<String>,
        gone: Set<String>,
    ) = path in made || (path !in gone && root.resolve(path).isDirectory())

    /**
     * Where [folder], an ID folder or a folder in one, is now when its ID folder is gone: the same
     * place in the ID folder that has its number now. Null when it is there, or none has it.
     */
    private fun byNumber(
        folder: String,
        made: Set<String>,
        gone: Set<String>,
    ): String? {
        val place = Location.of(folder)
        val id = place.id?.takeIf { place.zone == Location.Zone.VAULT } ?: return null
        val home = idFolderOf(folder)
        if (there(home, made, gone)) return null
        return idFolderNow(home, made, gone)?.let { it + folder.removePrefix(home) }
    }

    /**
     * The ID folder that [home], which is gone, is now: the one in its category with
     * the same name after the number, renumbered; else the one with its number, renamed. Null when
     * neither is there.
     */
    private fun idFolderNow(
        home: String,
        made: Set<String>,
        gone: Set<String>,
    ): String? {
        val id = Location.of(home).id ?: return null
        val sameName =
            (jdFolders.filter { it !in gone } + made)
                .filter { it != home }
                .filter { folder ->
                    val other = Location.of(folder).id
                    other != null && other.category == id.category && other.name == id.name
                }.distinct()
        return sameName.singleOrNull() ?: numbered(id.code, made, gone)
    }

    /** [path] under the folder that has its parent's number now, when that is another. */
    private fun underParent(
        path: String,
        made: Set<String>,
        gone: Set<String>,
    ): String {
        val parent = path.substringBeforeLast('/', "")
        if (parent.isEmpty() || there(parent, made, gone)) return path
        val number = Location.of(parent).number ?: return path
        return numbered(number, made, gone)?.let { "$it/${folderName(path)}" } ?: path
    }

    /** Every area, category and ID folder on disk, by vault-relative path. */
    private val jdFolders: List<String> by lazy { JohnnyDecimal.folders(root) }

    /**
     * The area, category or ID folder with Johnny.Decimal [number] ("40-49", "42", "42.01"), on disk
     * or made by the plan; null when none has it. One number names one folder.
     */
    private fun numbered(
        number: String,
        made: Set<String>,
        gone: Set<String>,
    ): String? = (jdFolders.filter { it !in gone } + made).firstOrNull { Location.of(it).number == number }

    /** How a folder at [path]'s level is named, for a refusal. */
    private fun namingHint(path: String): String {
        val parent = path.substringBeforeLast('/', "")
        val above = Location.of(parent)
        return when (path.count { it == '/' }) {
            0 -> "an area is named like \"40-49 Name\", from 10-19 to 90-99"
            1 ->
                above.area?.let { a ->
                    "a category in ${folderName(
                        parent,
                    )} is named like \"${a.digit}1 Name\", from ${a.digit}0 to ${a.digit}9"
                } ?: "a category goes in an area"
            2 ->
                above.category?.let { c ->
                    val nn = "%02d".format(c.number)
                    "an ID in ${folderName(parent)} is named like \"$nn.01 Name\", from $nn.01 to $nn.99"
                } ?: "an ID folder goes in a category"
            else -> "chiro makes areas, categories and ID folders only"
        }
    }

    /** Why [name] cannot be a folder's name; null when it can. The rules of a document's name, without the extension. */
    private fun folderNameProblem(name: String): String? =
        when {
            name.isBlank() -> "a folder needs a name"
            name != Normalizer.normalize(name, Normalizer.Form.NFC) -> "\"$name\" is not Unicode NFC"
            name.any {
                it in "\\/:*?\"<>|#^[]" || it.code < 32
            } -> "\"$name\" contains a character folder names may not have"
            name.length > VaultScanner.MAX_NAME -> "\"$name\" is longer than ${VaultScanner.MAX_NAME} characters"
            name.trim(' ', '.') != name -> "\"$name\" starts or ends with a space or dot"
            else -> null
        }

    /**
     * Refuses to put a document in [folder] when its ID folder is gone since the plan was made,
     * renamed or deleted: the drift check sees files, not folders, and making the folder
     * again would give its number to a second folder.
     */
    private fun requireHome(folder: String) {
        val place = Location.of(folder)
        if (place.zone != Location.Zone.VAULT || place.id == null) return
        val home = idFolderOf(folder)
        if (!root
                .resolve(
                    home,
                ).isDirectory()
        ) {
            throw PlanRejected(listOf("${folderName(home)} is no longer there; plan again"))
        }
    }

    /**
     * The tier [doc] left the vault with, at [from], counting the notes of folders that are gone
     * from the trash, and the one it gets as [moved].
     */
    private fun restoreTiers(
        doc: Document,
        from: String,
        moved: Document,
    ): Pair<String?, String?> {
        val p = policies ?: return null to null
        val before =
            TierResolver(p, snapshot.folderNotesWithTrashed(), today())
                .resolve(doc.copy(location = Location.of(from)))
                .effective
        return before to planResolver()!!.resolve(moved).effective
    }

    private fun folderName(path: String) = path.trimEnd('/').substringAfterLast('/')

    private fun plural(
        n: Int,
        what: String,
    ) = if (n == 1) "1 $what" else "$n ${what}s"

    // ------------------------------------------------------------------ files

    private fun filesOf(doc: Document): List<String> = listOfNotNull(doc.path, doc.notesPath?.takeIf { it != doc.path })

    /** The frontmatter of the file at vault-relative [path]; null when it has none or cannot be read. */
    private fun frontmatterAt(path: String): Map<String, Any?>? =
        runCatching { Frontmatter.parse(root.resolve(path).readText())?.data }.getOrNull()

    private fun hashOrAbsent(path: String): String =
        root.resolve(path).let {
            if (it.exists()) VaultScanner.sha256(it) else ABSENT
        }

    private fun relocate(
        doc: Document,
        folder: String,
        name: String,
    ): Document {
        val path = "$folder/$name"
        return doc.copy(
            path = path,
            notesPath =
                if (doc.kind ==
                    Document.Kind.FILE
                ) {
                    "$path.md"
                } else {
                    path
                },
            location = Location.of(folder),
        )
    }

    /** Moves a document and its notes file; keeps `file` in the notes file in step with the name. */
    private fun moveFiles(
        doc: Document,
        folder: String,
        wanted: String,
        rollback: ArrayDeque<() -> Unit>,
    ): Document {
        val name = freeName(folder, wanted, doc)
        val target = relocate(doc, folder, name)
        root.resolve(folder).createDirectories()
        for ((from, to) in filesOf(doc).zip(filesOf(target))) {
            if (from == to) continue
            val source = root.resolve(from)
            val destination = root.resolve(to)
            source.moveTo(destination)
            rollback.addLast { destination.moveTo(source) }
        }
        if (doc.kind == Document.Kind.FILE &&
            name != doc.fileName
        ) {
            // The notes file names its document twice: `file:` and the embed Obsidian shows.
            val notes = root.resolve(target.notesPath!!)
            val text = notes.readText()
            val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap()).apply { this["file"] = name }
            val updated = FrontmatterWriter.write(text, data).replace("![[${doc.fileName}]]", "![[$name]]")
            writeText(notes, updated, rollback)
        }
        return target.copy(
            meta =
                NotesMeta(
                    target.meta.raw + if (doc.kind == Document.Kind.FILE) mapOf("file" to name) else emptyMap(),
                ),
        )
    }

    /**
     * `filed` for a document [moved] from where [doc] was: the time now when it comes into
     * an ID folder it was not in; gone when it goes back into the inbox, as it was before its filing.
     * Returns [moved] with the notes file's keys as they are now.
     */
    private fun filedStamp(
        doc: Document,
        moved: Document,
        rollback: ArrayDeque<() -> Unit>,
    ): Document {
        if (moved.notesPath == null) return moved
        val filing = Filed.isFiling(doc.location.folder, moved.location.folder)
        val unfiled = moved.location.zone == Location.Zone.INBOX && Filed.KEY in moved.meta.raw
        if (!filing && !unfiled) return moved
        val stamp = Filed.format(clock.instant(), zone)
        updateFrontmatter(moved, rollback) { if (filing) it[Filed.KEY] = stamp else it.remove(Filed.KEY) }
        val raw = if (filing) moved.meta.raw + (Filed.KEY to stamp) else moved.meta.raw - Filed.KEY
        return moved.copy(meta = NotesMeta(raw))
    }

    /** A document that comes into chiro straight in an ID folder is filed when it is added. */
    private fun filedOnArrival(
        folder: String,
        data: MutableMap<String, Any?>,
    ) {
        if (Filed.inIdFolder(folder)) data[Filed.KEY] = data["added"]
    }

    private fun updateFrontmatter(
        doc: Document,
        rollback: ArrayDeque<() -> Unit>,
        change: (MutableMap<String, Any?>) -> Unit,
    ) {
        val file = root.resolve(doc.notesPath ?: doc.path)
        val text = file.readText()
        val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
        change(data)
        writeText(file, FrontmatterWriter.write(text, data), rollback)
    }

    /**
     * Puts what a plan sets into [data], the head of a document. In a notes file that stands
     * [beside] a file, no value opens a template command ([NoteText.inert]): a title, a
     * correspondent or a tag can come from a stranger's text, from a file's name or from a client,
     * and a note program's plugin can run such a command when the note appears in its folder. A
     * Markdown document's head is its author's, and is written as given.
     */
    private fun put(
        data: MutableMap<String, Any?>,
        set: Map<String, JsonElement>,
        beside: Boolean,
    ) {
        set.forEach { (key, value) -> data[key] = (if (beside) NoteText.inert(value) else value).toYamlValue() }
    }

    /**
     * Moves [doc]'s file into a trash entry of its own, [entryId], with a copy of its notes file
     * ([data], [notesText]) marked as trashed and `replaced_by` the document; returns the file's
     * path in the trash. Used when OCR replaces a file, and when an undo of OCR replaces it back.
     */
    private fun trashVersion(
        doc: Document,
        entryId: String,
        data: Map<String, Any?>,
        notesText: String,
        plan: Plan,
        rollback: ArrayDeque<() -> Unit>,
    ): String {
        val folder = root.resolve(".trash/${today()}_$entryId")
        val path = ".trash/${today()}_$entryId/${doc.fileName}"
        folder.createDirectories()
        rollback.addLast { if (folder.exists() && folder.listDirectoryEntries().isEmpty()) Files.delete(folder) }
        val source = root.resolve(doc.path)
        val target = root.resolve(path)
        source.moveTo(target)
        rollback.addLast { target.moveTo(source) }
        val entry = LinkedHashMap(data)
        entry["id"] = entryId
        entry[NotesMeta.TRASHED_AT] = clock.instant().toString()
        entry[NotesMeta.TRASHED_FROM] = doc.location.folder
        entry[NotesMeta.TRASHED_BY] = plan.by
        entry[NotesMeta.TRASHED_PLAN] = plan.id
        entry[NotesMeta.REPLACED_BY] = doc.meta.id
        writeText(root.resolve("$path.md"), FrontmatterWriter.write(notesText, entry), rollback)
        return path
    }

    /**
     * Moves [from], an OCR result in `.chiro/ocr/` or a file in a trash entry, to [to]. A trash
     * entry it empties goes with its notes file: its file lives on as the document's.
     */
    private fun takeFile(
        from: String,
        to: String,
        rollback: ArrayDeque<() -> Unit>,
    ) {
        val source = root.resolve(from)
        val target = root.resolve(to)
        source.moveTo(target)
        rollback.addLast { target.moveTo(source) }
        if (!from.startsWith(".trash/")) return
        val notes = root.resolve("$from.md")
        if (notes.exists()) {
            val old = notes.readText()
            Files.delete(notes)
            rollback.addLast { notes.writeText(old) }
        }
        val folder = source.parent
        if (folder.exists() && folder.listDirectoryEntries().isEmpty()) {
            Files.delete(folder)
            rollback.addLast { folder.createDirectories() }
        }
    }

    private fun writeText(
        file: Path,
        text: String,
        rollback: ArrayDeque<() -> Unit>,
    ) {
        val old = if (file.exists()) file.readText() else null
        file.parent.createDirectories()
        file.writeText(text)
        rollback.addLast { if (old == null) file.deleteIfExists() else file.writeText(old) }
    }

    /**
     * [wanted] if nothing else in [folder] has that name (ignoring case), else "name (2).ext", ….
     * A [markdown] document also may not take the name of another file's notes file.
     */
    private fun freeName(
        folder: String,
        wanted: String,
        self: Document?,
        markdown: Boolean = false,
    ): String {
        val dir = root.resolve(folder)
        val taken =
            if (dir.isDirectory()) {
                dir.listDirectoryEntries().map { it.name.lowercase() }.toSet() -
                    setOfNotNull(self?.fileName?.lowercase(), self?.fileName?.let { "$it.md".lowercase() })
            } else {
                emptySet()
            }
        var candidate = wanted
        var n = 2
        while (candidate.lowercase() in taken ||
            "$candidate.md".lowercase() in taken &&
            self?.kind == Document.Kind.FILE ||
            markdown &&
            candidate.lowercase().removeSuffix(".md") in taken
        ) {
            candidate = FileNames.numbered(wanted, n++)
        }
        return candidate
    }

    private fun nameProblem(
        name: String,
        current: String,
    ): String? =
        when {
            name != Normalizer.normalize(name, Normalizer.Form.NFC) -> "\"$name\" is not Unicode NFC"
            name.any {
                it in "\\/:*?\"<>|#^[]" || it.code < 32
            } -> "\"$name\" contains a character file names may not have"
            name
                .substringBeforeLast(
                    '.',
                ).length > VaultScanner.MAX_NAME -> "\"$name\" is longer than ${VaultScanner.MAX_NAME} characters"
            !name
                .substringAfterLast(
                    '.',
                    "",
                ).equals(
                    current.substringAfterLast('.', ""),
                    ignoreCase = true,
                ) -> "a rename cannot change the extension"
            name.trim(' ', '.') != name -> "\"$name\" starts or ends with a space or dot"
            else -> null
        }

    private fun sanitize(text: String): String {
        var base =
            Normalizer
                .normalize(text, Normalizer.Form.NFC)
                .map {
                    if (it in "\\/:*?\"<>|#^[]" ||
                        it.code < 32
                    ) {
                        '-'
                    } else {
                        it
                    }
                }.joinToString("")
        base = base.trim(' ', '.')
        return if (base.length >
            VaultScanner.MAX_NAME
        ) {
            base.take(VaultScanner.MAX_NAME - 1).trimEnd(' ', '.', '-') + "…"
        } else {
            base
        }
    }

    private fun tierChange(
        before: Document,
        after: Document,
    ): Pair<String?, String?> =
        planResolver()?.let { it.resolve(before).effective to it.resolve(after).effective } ?: (null to null)

    /** [resolver], with the folder notes the plan being proposed creates. */
    private fun planResolver(): TierResolver? =
        if (createdNotes.isEmpty()) {
            resolver
        } else {
            policies?.let { TierResolver(it, snapshot.folderNotes + createdNotes, today()) }
        }

    /** A new folder note's frontmatter: `tier` only when one is chosen. */
    private fun folderNote(tier: String?): Map<String, Any?> =
        linkedMapOf<String, Any?>("chiro" to 0).apply { tier?.let { put("tier", it) } }

    private fun looser(
        a: String,
        b: String,
    ) = policies != null && policies.rank(a) < policies.rank(b)

    private fun isFilingTarget(target: Location) =
        (target.zone == Location.Zone.VAULT && target.id != null) || target.zone == Location.Zone.INBOX

    private fun today(): LocalDate = LocalDate.ofInstant(clock.instant(), zone)

    private fun notesSection(body: String): String =
        body.substringAfter("## Notes\n", "").substringBefore("\n## ").trimEnd()

    private fun replaceNotesSection(
        text: String,
        notes: String,
    ): String {
        val marker = "## Notes\n"
        val start = text.indexOf(marker)
        if (start < 0) return text.trimEnd() + "\n\n$marker${notes.trim()}\n"
        val from = start + marker.length
        val end = text.indexOf("\n## ", from).let { if (it < 0) text.length else it + 1 }
        return text.substring(0, from) + notes.trim() + "\n" + (if (end < text.length) "\n" else "") +
            text.substring(end)
    }

    companion object {
        /** A SHA-256 as the notes file writes it: 64 lower-case hex digits. */
        private val SHA256 = Regex("[0-9a-f]{64}")

        const val ABSENT = "absent"
        const val BULK = 20

        /** Up to this many decrypted documents are each a risk by name; more are one line. */
        const val DECRYPTS_NAMED = 3

        /** What starts each of [PlanRejected.reasons]: the operation it is about, counted from 1. */
        val OPERATION = Regex("^operation \\d+: ")

        /** How long a plan waits for approval before it expires. */
        val MAX_AGE: Duration = Duration.ofHours(24)

        /** Whether [plan] was made more than [maxAge] before [now]. */
        fun expired(
            plan: Plan,
            now: Instant,
            maxAge: Duration = MAX_AGE,
        ): Boolean = Instant.parse(plan.created).plus(maxAge).isBefore(now)

        /** Where chiro keeps OCR results until a plan puts them in place. */
        const val OCR_STAGING = ".chiro/ocr"

        /** The keys an OCR operation writes. */
        private val OCR_KEYS = listOf("ocr", "pages", "flags")

        /** Keys a plan never writes: chiro keeps them in step itself (identity, pairing, lifecycle). */
        val IDENTITY_KEYS = setOf("chiro", "id", "file", "sha256") + NotesMeta.TRASH_KEYS + NotesMeta.ENCRYPTION_KEYS

        /** Where a plain file waits while the plan that encrypts it runs; deleted when it is through. */
        const val ENCRYPT_STAGING = ".chiro/encrypting"

        /**
         * Where the owner's browser leaves the files it decrypted for a plan:
         * `.chiro/decrypt/<plan>/<document id>`.
         */
        const val DECRYPT_STAGING = ".chiro/decrypt"

        /** The inbox's review state: you and chiro clear it when filing; clients never touch it. */
        fun isInboxKey(key: String) = key == "status" || key.startsWith(NotesMeta.SUGGESTED)
    }
}

/**
 * A folder note is the owner's text: going to the trash and back changes only the
 * `trashed_*` lines; every other line stays as it was, quotes and comments included.
 */
internal object FolderNoteText {
    private val BOM = Char(0xFEFF).toString()

    /** [text] with [keys] as the last lines of its frontmatter; a note without one gets one. */
    fun withTrashKeys(
        text: String,
        keys: Map<String, String>,
    ): String {
        val lines = keys.entries.joinToString("") { (k, v) -> "$k: ${FrontmatterWriter.scalar(v)}\n" }
        val normalized = text.removePrefix(BOM).replace("\r\n", "\n")
        val end = end(normalized) ?: return "---\nchiro: 0\n$lines---\n$normalized"
        return normalized.substring(0, end + 1) + lines + normalized.substring(end + 1)
    }

    /** [text] without the `trashed_*` lines [withTrashKeys] added. */
    fun withoutTrashKeys(text: String): String {
        val normalized = text.removePrefix(BOM).replace("\r\n", "\n")
        val end = end(normalized) ?: return normalized
        val kept =
            normalized
                .substring(4, end + 1)
                .lines()
                .dropLast(1)
                .filterNot { line -> NotesMeta.TRASH_KEYS.any { line.startsWith("$it:") } }
        return "---\n" + kept.joinToString("") { "$it\n" } + normalized.substring(end + 1)
    }

    /**
     * [text] with the first line of its body `# [new]` when it is `# [old]`, the heading chiro writes
     * into a new folder's note; any other text stays as it is, line endings included.
     */
    fun withHeading(
        text: String,
        old: String,
        new: String,
    ): String {
        val lines = text.split("\n")
        var i = 0
        if (lines.first().removePrefix(BOM).trimEnd('\r') == "---") {
            i = 1
            while (i < lines.size && lines[i].trimEnd('\r') != "---") i++
            if (i >= lines.size) return text
            i++
        }
        while (i < lines.size && lines[i].isBlank()) i++
        if (i >= lines.size || lines[i].removePrefix(BOM).trimEnd('\r') != "# $old") return text
        val line = lines[i]
        val retitled = line.substring(0, line.indexOf('#')) + "# $new" + (if (line.endsWith("\r")) "\r" else "")
        return (lines.take(i) + retitled + lines.drop(i + 1)).joinToString("\n")
    }

    /** Where the frontmatter's closing `---` line starts, less one: the newline before it. */
    private fun end(text: String): Int? {
        if (!text.startsWith("---\n")) return null
        return text.indexOf("\n---\n", startIndex = 3).takeIf { it >= 0 }
            ?: text.indexOf("\n---", startIndex = 3).takeIf { it >= 0 && it + 4 == text.length }
    }
}
