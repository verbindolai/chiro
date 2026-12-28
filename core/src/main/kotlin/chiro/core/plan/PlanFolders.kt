package chiro.core.plan

import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.isDirectory

/**
 * The areas, categories and ID folders a plan names, found by their Johnny.Decimal number when the
 * path is gone. In every function `made` and `gone` are the folders that earlier operations of the
 * same plan bring in and take away.
 */
internal class PlanFolders(
    private val root: Path,
    private val snapshot: VaultSnapshot,
    private val byId: Map<String, Document>,
    private val clock: Clock,
) {
    /**
     * [ops] with the ids chiro gives when a plan is made, and the folders they name found by their
     * Johnny.Decimal number when the path is gone: a `restore` goes to the folder
     * that has its number now, else after the operations that bring its folders back; a `move`,
     * `rename_folder` or `restore_folder` (an undo made before a folder was renamed) to the folder that
     * has the number now.
     */
    fun prepare(ops: List<Op>): List<Op> {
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
    fun numbered(
        number: String,
        made: Set<String>,
        gone: Set<String>,
    ): String? = (jdFolders.filter { it !in gone } + made).firstOrNull { Location.of(it).number == number }
}
