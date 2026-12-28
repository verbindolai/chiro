package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.text.NoteText
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

// How [ApplyRun] carries out the operations that bring a file in or keep its notes file in step.
// Each returns the operations that undo it.

internal fun ApplyRun.applyAdopt(op: Adopt): List<Op> {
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
            "date" to context.today().toString(),
            "date_source" to "received",
            "added" to now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            "source" to "upload",
        )
    filedOnArrival(folder, data)
    put(data, op.set, beside = true)
    writeText(
        root.resolve("${op.path}.md"),
        FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n",
    )
    docs[id] = Document(op.path, "${op.path}.md", Location.of(folder), NotesMeta(data), Document.Kind.FILE)
    event(JournalEvent.DOCUMENT_ADDED, id, path = op.path)
    return listOf(Unadopt(id))
}

internal fun ApplyRun.applyImportFile(op: ImportFile): List<Op> {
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
    data["date"] = context.today().toString()
    data["date_source"] = "received"
    data["added"] = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    filedOnArrival(folder, data)
    data["source"] = "import"
    put(data, op.set, beside = !markdown)
    if (markdown) {
        writeText(target, FrontmatterWriter.write(Path.of(op.source).readText(), data))
    } else {
        writeText(
            root.resolve("$path.md"),
            FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n",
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
    return listOf(Trash(id))
}

internal fun ApplyRun.applyUnadopt(op: Unadopt): List<Op> {
    val doc = docs.getValue(op.doc)
    val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
    val data = Frontmatter.parse(notes.readText())?.data ?: emptyMap()
    val text = notes.readText()
    Files.delete(notes)
    rollback.addLast { notes.writeText(text) }
    docs.remove(op.doc)
    event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
    val keep = data.filterKeys { it !in setOf("chiro", "id", "file", "sha256") }
    return listOf(Adopt(doc.path, keep.mapValues { it.value.toJsonElement() }, op.doc))
}

internal fun ApplyRun.applyPairNotes(op: PairNotes): List<Op> {
    // The notes file goes beside its document and names it again, in `file:` and in the embed.
    val source = root.resolve(op.notes)
    val text = source.readText()
    val name = op.to.substringAfterLast('/')
    val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
    val old = data["file"]?.toString()
    data["file"] = name
    val written = FrontmatterWriter.write(text, data)
    val updated = old?.let { written.replace("![[$it]]", "![[$name]]") } ?: written
    writeText(root.resolve("${op.to}.md"), updated)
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
    return emptyList()
}

internal fun ApplyRun.applyNewId(op: NewId): List<Op> {
    val id = op.id ?: error("new_id without an id")
    val file = root.resolve(op.notes)
    val text = file.readText()
    val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
    data["id"] = id
    writeText(file, FrontmatterWriter.write(text, data))
    val copy = snapshot.documents.firstOrNull { it.notesPath == op.notes }
    copy?.let { docs[id] = it.copy(meta = NotesMeta(data)) }
    event(JournalEvent.DOCUMENT_METADATA, id, path = copy?.path ?: op.notes)
    return emptyList()
}

internal fun ApplyRun.applyAcceptEdit(op: AcceptEdit): List<Op> {
    val doc = docs.getValue(op.doc)
    val notes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
    val text = notes.readText()
    val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
    data["sha256"] = op.sha256
    // The new bytes' own check; flags only ever get added.
    val flags = Flags.union(NotesMeta(data).flags, op.flags)
    if (flags.isNotEmpty()) data["flags"] = flags
    op.pages?.let { data["pages"] = it }
    writeText(notes, FrontmatterWriter.write(text, data))
    docs[op.doc] = doc.copy(meta = NotesMeta(data))
    event(JournalEvent.DOCUMENT_METADATA, op.doc, path = doc.path)
    return emptyList()
}
