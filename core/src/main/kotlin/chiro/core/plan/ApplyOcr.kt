package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrText
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

// How [ApplyRun] puts an OCR result in place, and takes it back.

/** The keys an OCR operation writes. */
private val OCR_KEYS = listOf("ocr", "pages", "flags")

internal fun ApplyRun.applyOcr(op: Ocr): List<Op> {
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
                trashVersion(doc, op.trash ?: error("ocr without a trash id"), data, text)
            takeFile(op.pdf, doc.path)
            val file = root.resolve(doc.path)
            data["sha256"] = VaultScanner.sha256(file)
            data["ocr"] = true
            OcrCheck.pdf(file)?.pages?.let { data["pages"] = it }
            // The OCR'd file's own check; flags only ever get added.
            val flags = Flags.union(NotesMeta(data).flags, op.flags)
            if (flags.isNotEmpty()) data["flags"] = flags
            from = op.trash
            event(JournalEvent.DOCUMENT_TRASHED, op.trash, from = doc.path, to = trashed)
            event(JournalEvent.DOCUMENT_CHANGED, op.doc, path = doc.path, sha256 = data["sha256"] as String)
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
    writeText(notes, FrontmatterWriter.write(updated, data))
    docs[op.doc] = doc.copy(meta = NotesMeta(data))
    return listOf(
        Unocr(
            op.doc,
            from = from,
            set = had,
            unset = OCR_KEYS.filter { it !in had && it in data },
            text = if (found != null) OcrText.of(fm?.body ?: "") ?: "" else null,
        ),
    )
}

internal fun ApplyRun.applyUnocr(op: Unocr): List<Op> {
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
        redo = trashVersion(doc, op.trash ?: error("unocr without a trash id"), data, text)
        takeFile(entry.path, doc.path)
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
    writeText(notes, FrontmatterWriter.write(updated, data))
    docs[op.doc] = doc.copy(meta = NotesMeta(data))
    event(
        if (op.from != null) JournalEvent.DOCUMENT_CHANGED else JournalEvent.DOCUMENT_METADATA,
        op.doc,
        path = doc.path,
    )
    return listOf(
        Ocr(
            op.doc,
            input = VaultScanner.sha256(root.resolve(doc.path)),
            pdf = redo,
            text = removed,
        ),
    )
}

/**
 * Moves [doc]'s file into a trash entry of its own, [entryId], with a copy of its notes file
 * ([data], [notesText]) marked as trashed and `replaced_by` the document; returns the file's
 * path in the trash. Used when OCR replaces a file, and when an undo of OCR replaces it back.
 */
private fun ApplyRun.trashVersion(
    doc: Document,
    entryId: String,
    data: Map<String, Any?>,
    notesText: String,
): String {
    val folder = root.resolve(".trash/${context.today()}_$entryId")
    val path = ".trash/${context.today()}_$entryId/${doc.fileName}"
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
    writeText(root.resolve("$path.md"), FrontmatterWriter.write(notesText, entry))
    return path
}

/**
 * Moves [from], an OCR result in `.chiro/ocr/` or a file in a trash entry, to [to]. A trash
 * entry it empties goes with its notes file: its file lives on as the document's.
 */
private fun ApplyRun.takeFile(
    from: String,
    to: String,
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
