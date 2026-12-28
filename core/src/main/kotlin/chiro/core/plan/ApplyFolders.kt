package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.util.Ulid
import chiro.core.vault.FolderNote
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

// How [ApplyRun] carries out the operations on folders and their notes.
// Each returns the operations that undo it.

internal fun ApplyRun.applyNameFolderNote(op: NameFolderNote): List<Op> {
    val folder = op.folder.trim('/')
    val from = "$folder/${op.from}"
    val to = "$folder/${FolderNote.fileName(folder)}"
    root.resolve(from).moveTo(root.resolve(to))
    rollback.addLast { root.resolve(to).moveTo(root.resolve(from)) }
    event(JournalEvent.FOLDER_NOTE, null, path = folder, from = from, to = to)
    return emptyList()
}

internal fun ApplyRun.applyCreateFolder(op: CreateFolder): List<Op> {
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
    )
    event(JournalEvent.FOLDER_CREATED, null, path = path)
    return listOf(RemoveFolder(path))
}

internal fun ApplyRun.applyRemoveFolder(op: RemoveFolder): List<Op> {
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
        val folder = root.resolve(".trash/${context.today()}_$entry")
        folder.createDirectories()
        rollback.addLast {
            if (folder.exists() && folder.listDirectoryEntries().isEmpty()) {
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
        trashed = ".trash/${context.today()}_$entry/${noteFile.name}"
        writeText(root.resolve(trashed), FolderNoteText.withTrashKeys(text, keys))
        Files.delete(noteFile)
        rollback.addLast { noteFile.writeText(text) }
    }
    Files.delete(dir)
    rollback.addLast { dir.createDirectories() }
    event(JournalEvent.FOLDER_REMOVED, null, path = path, to = trashed)
    return listOf(RestoreFolder(path, op.trash.takeIf { trashed != null }))
}

internal fun ApplyRun.applyRestoreFolder(op: RestoreFolder): List<Op> {
    val path = op.path.trim('/')
    val dir = root.resolve(path)
    dir.createDirectories()
    rollback.addLast { if (dir.exists() && dir.listDirectoryEntries().isEmpty()) Files.delete(dir) }
    val note = op.from?.let { entry -> snapshot.trashedFolderNotes.first { it.entry == entry } }
    if (note != null) {
        val source = root.resolve(note.path)
        val text = source.readText()
        writeText(dir.resolve(FolderNote.fileName(path)), FolderNoteText.withoutTrashKeys(text))
        Files.delete(source)
        rollback.addLast { source.writeText(text) }
        val entry = source.parent
        if (entry.listDirectoryEntries().isEmpty()) {
            Files.delete(entry)
            rollback.addLast { entry.createDirectories() }
        }
    }
    event(JournalEvent.FOLDER_CREATED, null, path = path, from = note?.path)
    return listOf(RemoveFolder(path))
}

internal fun ApplyRun.applyRenameFolder(op: RenameFolder): List<Op> {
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
    moveEntry(source, target)
    // Its folder note follows by exact name, and its first heading when that is the old name.
    if (target.listDirectoryEntries().any { it.name == "$old.md" }) {
        val note = target.resolve("${op.name}.md")
        moveEntry(target.resolve("$old.md"), note)
        val text = note.readText()
        val retitled = FolderNoteText.withHeading(text, old, op.name)
        if (retitled != text) writeText(note, retitled)
    }
    event(JournalEvent.FOLDER_MOVED, null, from = path, to = renamed)
    val inside = { folder: String -> folder == path || folder.startsWith("$path/") }
    for ((id, doc) in docs.entries.toList().sortedBy { it.value.path }) {
        if (doc.location.zone != Location.Zone.VAULT || !inside(doc.location.folder)) continue
        val moved = relocate(doc, renamed + doc.location.folder.removePrefix(path), doc.fileName)
        docs[id] = moved
        event(JournalEvent.DOCUMENT_MOVED, id, from = doc.path, to = moved.path)
    }
    return listOf(RenameFolder(renamed, old, op.renumber))
}

/**
 * Renames [from] to [to], a file or folder in the same folder. A change of case only goes by a
 * hidden name in between: on a case-insensitive disk the two names are the same file, and a
 * plain move would leave the old one.
 */
private fun ApplyRun.moveEntry(
    from: Path,
    to: Path,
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
