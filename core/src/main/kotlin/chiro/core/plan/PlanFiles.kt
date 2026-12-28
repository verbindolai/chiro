package chiro.core.plan

import chiro.core.text.NoteText
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Filed
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import kotlinx.serialization.json.JsonElement
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

// The changes [ApplyRun] makes to files and notes files. Each leaves its way back in [ApplyRun.rollback].

/** Moves a document and its notes file; keeps `file` in the notes file in step with the name. */
internal fun ApplyRun.moveFiles(
    doc: Document,
    folder: String,
    wanted: String,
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
    if (doc.kind == Document.Kind.FILE && name != doc.fileName) {
        // The notes file names its document twice: `file:` and the embed Obsidian shows.
        val notes = root.resolve(target.notesPath!!)
        val text = notes.readText()
        val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap()).apply { this["file"] = name }
        val updated = FrontmatterWriter.write(text, data).replace("![[${doc.fileName}]]", "![[$name]]")
        writeText(notes, updated)
    }
    return target.copy(
        meta =
            NotesMeta(
                target.meta.raw + if (doc.kind == Document.Kind.FILE) mapOf("file" to name) else emptyMap(),
            ),
    )
}

internal fun ApplyRun.writeText(
    file: Path,
    text: String,
) {
    val old = if (file.exists()) file.readText() else null
    file.parent.createDirectories()
    file.writeText(text)
    rollback.addLast { if (old == null) file.deleteIfExists() else file.writeText(old) }
}

internal fun ApplyRun.updateFrontmatter(
    doc: Document,
    change: (MutableMap<String, Any?>) -> Unit,
) {
    val file = root.resolve(doc.notesPath ?: doc.path)
    val text = file.readText()
    val data = LinkedHashMap(Frontmatter.parse(text)?.data ?: emptyMap())
    change(data)
    writeText(file, FrontmatterWriter.write(text, data))
}

/**
 * Puts what a plan sets into [data], the head of a document. In a notes file that stands
 * [beside] a file, no value opens a template command ([NoteText.inert]): a title, a
 * correspondent or a tag can come from a stranger's text, from a file's name or from a client,
 * and a note program's plugin can run such a command when the note appears in its folder. A
 * Markdown document's head is its author's, and is written as given.
 */
internal fun ApplyRun.put(
    data: MutableMap<String, Any?>,
    set: Map<String, JsonElement>,
    beside: Boolean,
) {
    set.forEach { (key, value) -> data[key] = (if (beside) NoteText.inert(value) else value).toYamlValue() }
}

/**
 * [wanted] if nothing else in [folder] has that name (ignoring case), else "name (2).ext", ….
 * A [markdown] document also may not take the name of another file's notes file.
 */
internal fun ApplyRun.freeName(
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

/**
 * Refuses to put a document in [folder] when its ID folder is gone since the plan was made,
 * renamed or deleted: the drift check sees files, not folders, and making the folder
 * again would give its number to a second folder.
 */
internal fun ApplyRun.requireHome(folder: String) {
    val place = Location.of(folder)
    if (place.zone != Location.Zone.VAULT || place.id == null) return
    val home = idFolderOf(folder)
    if (!root.resolve(home).isDirectory()) {
        throw PlanRejected(listOf("${folderName(home)} is no longer there; plan again"))
    }
}

/**
 * `filed` for a document [moved] from where [doc] was: the time now when it comes into
 * an ID folder it was not in; gone when it goes back into the inbox, as it was before its filing.
 * Returns [moved] with the notes file's keys as they are now.
 */
internal fun ApplyRun.filedStamp(
    doc: Document,
    moved: Document,
): Document {
    if (moved.notesPath == null) return moved
    val filing = Filed.isFiling(doc.location.folder, moved.location.folder)
    val unfiled = moved.location.zone == Location.Zone.INBOX && Filed.KEY in moved.meta.raw
    if (!filing && !unfiled) return moved
    val stamp = Filed.format(clock.instant(), zone)
    updateFrontmatter(moved) { if (filing) it[Filed.KEY] = stamp else it.remove(Filed.KEY) }
    val raw = if (filing) moved.meta.raw + (Filed.KEY to stamp) else moved.meta.raw - Filed.KEY
    return moved.copy(meta = NotesMeta(raw))
}

/** A document that comes into chiro straight in an ID folder is filed when it is added. */
internal fun ApplyRun.filedOnArrival(
    folder: String,
    data: MutableMap<String, Any?>,
) {
    if (Filed.inIdFolder(folder)) data[Filed.KEY] = data["added"]
}
