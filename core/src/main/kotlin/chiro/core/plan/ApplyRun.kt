package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.vault.Document

/**
 * One plan being applied: its operations run in order, and should one fail, what the earlier ones did
 * is taken back. One [run] per instance.
 */
internal class ApplyRun(
    val context: PlanContext,
    val plan: Plan,
) {
    val root = context.root
    val snapshot = context.snapshot
    val clock = context.clock
    val zone = context.zone
    val encryption = context.encryption
    val encryptionRefused = context.encryptionRefused
    val sentTexts = context.sentTexts
    private val byId = context.byId

    /** The documents as the operations so far leave them. */
    val docs = byId.toMutableMap()

    /** How to take back what was done so far; the last step first. */
    val rollback = ArrayDeque<() -> Unit>()

    /** What is still to be cleared away once every operation went through. */
    val afterApply = mutableListOf<() -> Unit>()
    val events = mutableListOf<JournalEvent>()

    fun run(): PlanEngine.Applied {
        val inverse = mutableListOf<Op>()
        // For each document an `edit_note` names: whether every one of them wrote the `## Notes`
        // of a notes file, which stay readable, and none a Markdown document's own text.
        val wroteNotes = mutableMapOf<String, Boolean>()
        try {
            for (op in plan.ops) {
                if (op is EditNote) {
                    wroteNotes.merge(op.doc, docs[op.doc]?.kind != Document.Kind.MARKDOWN) { a, b -> a && b }
                }
                val undoThis = execute(op)
                inverse.addAll(0, undoThis)
            }
        } catch (e: Exception) {
            while (rollback.isNotEmpty()) runCatching { rollback.removeLast().invoke() }
            throw e
        }
        // Nothing is rolled back from here on: what an operation only set aside goes for good.
        afterApply.forEach { runCatching(it) }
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
        return PlanEngine.Applied(events, record, sealedNow.keys, notesOnly)
    }

    /** Runs one operation; returns the operations that undo it, in the order they must run. */
    private fun execute(op: Op): List<Op> =
        when (op) {
            is Move -> applyMove(op)
            is Rename -> applyRename(op)
            is SetMetadata -> applySetMetadata(op)
            is Trash -> applyTrash(op)
            is Restore -> applyRestore(op)
            is CreateNote -> applyCreateNote(op)
            is EditNote -> applyEditNote(op)
            is Adopt -> applyAdopt(op)
            is ImportFile -> applyImportFile(op)
            is Ocr -> applyOcr(op)
            is Unocr -> applyUnocr(op)
            is Unadopt -> applyUnadopt(op)
            is PairNotes -> applyPairNotes(op)
            is NewId -> applyNewId(op)
            is AcceptEdit -> applyAcceptEdit(op)
            is NameFolderNote -> applyNameFolderNote(op)
            is CreateFolder -> applyCreateFolder(op)
            is RemoveFolder -> applyRemoveFolder(op)
            is RestoreFolder -> applyRestoreFolder(op)
            is RenameFolder -> applyRenameFolder(op)
            is Encrypt -> applyEncrypt(op)
            is Decrypt -> applyDecrypt(op)
        }

    /** Notes for the journal what an operation did. */
    fun event(
        type: String,
        doc: String?,
        path: String? = null,
        from: String? = null,
        to: String? = null,
        sha256: String? = null,
    ) {
        events +=
            JournalEvent(
                type = type,
                by = plan.by,
                doc = doc,
                path = path,
                from = from,
                to = to,
                sha256 = sha256,
                plan = plan.id,
            )
    }
}
