package chiro.core.plan

import chiro.core.encryption.Sealed
import chiro.core.policy.TierResolver
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import java.nio.file.Path
import kotlin.io.path.isDirectory

/**
 * One plan being checked: what its operations so far leave behind, and what speaks against it. Every
 * operation is checked against the vault as the ones before it would leave it. One [check] per
 * instance; nothing in the vault changes.
 */
internal class Proposal(
    val context: PlanContext,
    val by: String,
) {
    val root = context.root
    val snapshot = context.snapshot
    val policies = context.policies
    val clock = context.clock
    val encryption = context.encryption
    val encryptionRefused = context.encryptionRefused
    val resolver = context.resolver
    val gone = context.gone
    val byId = context.byId

    /** A client or a synced mirror asks, not you or chiro: it may do less. */
    val client = by.startsWith("client:") || by.startsWith("mirror:")

    /** Why the plan is refused; empty when it is not. */
    val reasons = mutableListOf<String>()
    val risks = mutableListOf<String>()
    val effects = mutableListOf<Effect>()

    /** One risk per decrypted document, or one line for many of them. */
    val decrypting = mutableListOf<String>()

    /** The files the plan is made against, by their SHA-256: it goes stale when one changes. */
    private val before = sortedMapOf<String, String>()

    /** The documents the operations so far changed, as they leave them. */
    val current = mutableMapOf<String, Document>()

    /** Documents an earlier operation of this plan brings in, with the file that holds their bytes now. */
    val created = mutableMapOf<String, Path>()
    val createdFolders = mutableSetOf<String>()

    /** Folders an earlier operation of this plan removes. */
    val removedFolders = mutableSetOf<String>()

    /** Folder notes the plan creates, so tiers below them count them. */
    val createdNotes = mutableMapOf<String, FolderNote>()

    /** Folders an earlier operation of this plan renames, old path to new, in order. */
    val renames = mutableListOf<Pair<String, String>>()

    /**
     * `encrypt` operations whose document is not of an encrypted tier yet when they come: the
     * plan's later operations may take it there (the undo of "take it out and decrypt it"
     * encrypts first and moves back after). Checked against what the whole plan leaves.
     */
    val encryptedEarly = mutableListOf<Pair<Int, String>>()

    /** True while chiro checks the `encrypt` and `decrypt` it adds itself, whoever made the plan. */
    var adding = false
        private set

    /** Where the operation being checked stands in the plan, from 0. */
    var index = 0
        private set

    /** [index] as people count, from 1. */
    val n get() = index + 1

    /** The plan for [ops], with its effects and risks; throws [PlanRejected] with every reason against it. */
    fun check(ops: List<Op>): Plan {
        val prepared = context.folders.prepare(ops)
        prepared.forEachIndexed(::check)
        // Encryption follows the tier: chiro adds what the plan's own operations call for.
        val added = if (reasons.isEmpty()) sealing(prepared) else emptyList()
        adding = true
        added.forEachIndexed { i, op -> check(prepared.size + i, op) }
        for ((n, id) in encryptedEarly) {
            // As the file would be when the plan is through: under its own name, for the tier and the reason.
            val end =
                current[id]?.let { if (it.encrypted && it.meta.plainSha256 == null) plainForm(it) else it } ?: continue
            notEncryptedThere(end)?.let { reasons += "operation $n: $it" }
        }
        risks +=
            if (decrypting.size <= PlanEngine.DECRYPTS_NAMED) {
                decrypting
            } else {
                listOf("${decrypting.size} operations decrypt documents: the files are plain on the server again")
            }
        if (prepared.size >= PlanEngine.BULK) risks += "bulk change: ${prepared.size} operations"
        if (reasons.isNotEmpty()) throw PlanRejected(reasons)
        val all = prepared + added
        return Plan(Ulid.next(clock.instant()), by, clock.instant().toString(), all, before, effects, risks)
    }

    private fun check(
        index: Int,
        op: Op,
    ) {
        this.index = index
        when (op) {
            is Move -> checkMove(op)
            is Rename -> checkRename(op)
            is SetMetadata -> checkSetMetadata(op)
            is Trash -> checkTrash(op)
            is Restore -> checkRestore(op)
            is CreateNote -> checkCreateNote(op)
            is EditNote -> checkEditNote(op)
            is Adopt -> checkAdopt(op)
            is ImportFile -> checkImportFile(op)
            is Ocr -> checkOcr(op)
            is Unocr -> checkUnocr(op)
            is Unadopt -> checkUnadopt(op)
            is PairNotes -> checkPairNotes(op)
            is NewId -> checkNewId(op)
            is AcceptEdit -> checkAcceptEdit(op)
            is NameFolderNote -> checkNameFolderNote(op)
            is CreateFolder -> checkCreateFolder(op)
            is RemoveFolder -> checkRemoveFolder(op)
            is RestoreFolder -> checkRestoreFolder(op)
            is RenameFolder -> checkRenameFolder(op)
            is Encrypt -> checkEncrypt(op)
            is Decrypt -> checkDecrypt(op)
        }
    }

    /** Refuses the plan: [why] the operation being checked cannot be done. */
    fun refuse(why: String) {
        reasons += "operation $n: $why"
    }

    /** The file at [path] must still be as it is now when the plan is applied. */
    fun pin(path: String) {
        before.getOrPut(path) { context.hashOrAbsent(path) }
    }

    /** No file may be at [path] when the plan is applied. */
    fun pinAbsent(path: String) {
        before.getOrPut(path) { PlanEngine.ABSENT }
    }

    /** The document [id] as the operations so far leave it, its files pinned; null, and refused, when there is none. */
    fun document(id: String): Document? {
        val found = current[id] ?: byId[id]
        if (found == null) refuse("no document with id $id")
        byId[id]?.let { original -> filesOf(original).forEach(::pin) }
        return found
    }

    fun folderThere(path: String) =
        path in createdFolders || (path !in removedFolders && root.resolve(path).isDirectory())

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
        return TierResolver(p, notes, context.today())
    }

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

    fun tierChange(
        before: Document,
        after: Document,
    ): Pair<String?, String?> =
        planResolver()?.let { it.resolve(before).effective to it.resolve(after).effective } ?: (null to null)

    /** [resolver], with the folder notes the plan being proposed creates. */
    fun planResolver(): TierResolver? =
        if (createdNotes.isEmpty()) {
            resolver
        } else {
            policies?.let { TierResolver(it, snapshot.folderNotes + createdNotes, context.today()) }
        }

    /**
     * The tier [doc] left the vault with, at [from], counting the notes of folders that are gone
     * from the trash, and the one it gets as [moved].
     */
    fun restoreTiers(
        doc: Document,
        from: String,
        moved: Document,
    ): Pair<String?, String?> {
        val p = policies ?: return null to null
        val before =
            TierResolver(p, snapshot.folderNotesWithTrashed(), context.today())
                .resolve(doc.copy(location = Location.of(from)))
                .effective
        return before to planResolver()!!.resolve(moved).effective
    }
}
