package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.text.NoteText
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import java.nio.file.Files
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

// How [ApplyRun] carries out the operations on a document that chiro has already.
// Each returns the operations that undo it.

internal fun ApplyRun.applyMove(op: Move): List<Op> {
    val doc = docs.getValue(op.doc)
    requireHome(op.to.trim('/'))
    val moved = moveFiles(doc, op.to.trim('/'), doc.fileName)
    docs[op.doc] = filedStamp(doc, moved)
    event(JournalEvent.DOCUMENT_MOVED, op.doc, from = doc.path, to = moved.path)
    return listOfNotNull(
        Move(op.doc, doc.location.folder),
        Rename(op.doc, doc.fileName).takeIf {
            moved.fileName !=
                doc.fileName
        },
    )
}

internal fun ApplyRun.applyRename(op: Rename): List<Op> {
    val doc = docs.getValue(op.doc)
    val renamed = moveFiles(doc, doc.location.folder, nameFor(doc, op.name))
    docs[op.doc] = renamed
    event(JournalEvent.DOCUMENT_MOVED, op.doc, from = doc.path, to = renamed.path)
    return listOf(Rename(op.doc, doc.fileName))
}

internal fun ApplyRun.applySetMetadata(op: SetMetadata): List<Op> {
    val doc = docs.getValue(op.doc)
    val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
    val text = notes.readText()
    val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
    val oldSet = (op.set.keys + op.unset).filter { it in data }.associateWith { data[it].toJsonElement() }
    val added = op.set.keys.filter { it !in data }
    put(data, op.set, beside = doc.kind == Document.Kind.FILE)
    op.unset.forEach { data.remove(it) }
    writeText(notes, FrontmatterWriter.write(text, data))
    docs[op.doc] = doc.copy(meta = NotesMeta(data))
    event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
    return listOf(SetMetadata(op.doc, set = oldSet, unset = added))
}

internal fun ApplyRun.applyTrash(op: Trash): List<Op> {
    val doc = docs.getValue(op.doc)
    val trashed = moveFiles(doc, ".trash/${context.today()}_${op.doc}", doc.fileName)
    updateFrontmatter(trashed) {
        it[NotesMeta.TRASHED_AT] = clock.instant().toString()
        it[NotesMeta.TRASHED_FROM] = doc.location.folder
        it[NotesMeta.TRASHED_BY] = plan.by
        it[NotesMeta.TRASHED_PLAN] = plan.id
    }
    docs[op.doc] = trashed
    event(JournalEvent.DOCUMENT_TRASHED, op.doc, from = doc.path, to = trashed.path)
    return listOf(Restore(op.doc))
}

internal fun ApplyRun.applyRestore(op: Restore): List<Op> {
    val doc = docs.getValue(op.doc)
    val from = op.to ?: doc.meta.trashedFrom ?: error("${doc.path} has no ${NotesMeta.TRASHED_FROM}")
    val trashFolder = root.resolve(doc.location.folder)
    requireHome(from.trim('/'))
    val restored = moveFiles(doc, from.trim('/'), doc.fileName)
    updateFrontmatter(restored) { data -> NotesMeta.TRASH_KEYS.forEach { data.remove(it) } }
    if (trashFolder.exists() && trashFolder.listDirectoryEntries().isEmpty()) Files.delete(trashFolder)
    docs[op.doc] = restored
    event(JournalEvent.DOCUMENT_RESTORED, op.doc, from = doc.path, to = restored.path)
    return listOf(Trash(op.doc))
}

internal fun ApplyRun.applyCreateNote(op: CreateNote): List<Op> {
    val id = op.id ?: error("create_note without an id")
    val folder = op.folder.trim('/')
    requireHome(folder)
    val name = freeName(folder, sanitize("${context.today()} ${op.title}") + ".md", null)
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
            "date" to context.today().toString(),
            "date_source" to "document",
            "added" to now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            "source" to if (plan.byClient) plan.by else "cli",
            "author" to plan.by,
        )
    filedOnArrival(folder, data)
    val file = root.resolve("$folder/$name")
    writeText(file, FrontmatterWriter.write("", data) + "\n$heading\n\n${op.body.trim()}\n")
    docs[id] =
        Document(
            "$folder/$name",
            "$folder/$name",
            Location.of(folder),
            NotesMeta(data),
            Document.Kind.MARKDOWN,
        )
    event(JournalEvent.DOCUMENT_ADDED, id, path = "$folder/$name")
    return listOf(Trash(id))
}

internal fun ApplyRun.applyEditNote(op: EditNote): List<Op> {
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
    writeText(file, updated)
    event(
        if (doc.kind == Document.Kind.MARKDOWN) {
            JournalEvent.DOCUMENT_CHANGED
        } else {
            JournalEvent.DOCUMENT_METADATA
        },
        op.doc,
        path = doc.path,
    )
    return listOf(EditNote(op.doc, old))
}
