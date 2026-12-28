package chiro.core.plan

import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

// What [Proposal] checks for the operations on folders and their notes.

internal fun Proposal.checkNameFolderNote(op: NameFolderNote) {
    val folder = op.folder.trim('/')
    val name = FolderNote.fileName(folder)
    val from = "$folder/${op.from}"
    val data = context.frontmatterAt(from)
    when {
        client -> refuse("only chiro and you name folder notes")
        folder.isEmpty() || Location.of(folder).zone != Location.Zone.VAULT ->
            refuse("\"$folder\" is not a vault folder")
        '/' in op.from || op.from.startsWith(".") || !op.from.endsWith(".md") || op.from == name ->
            refuse("\"${op.from}\" is not a note under another name at the top of $folder")
        data == null || !FolderNote.isFolderNoteFrontmatter(data) -> refuse("$from is not a folder note")
        // By exact name: on a case-insensitive disk, a rename that changed only case finds the old one.
        root.resolve(folder).listDirectoryEntries().any { it.name == name } ->
            refuse("$folder has a folder note already")
        else -> {
            pin(from)
            if (!name.equals(op.from, ignoreCase = true)) pinAbsent("$folder/$name")
            // Named, its tier counts in full: it may open the folder up again.
            val lost = FolderNote(folder, data, lostName = op.from)
            val (tierBefore, tierAfter) =
                policies?.let { p ->
                    fun tier(note: FolderNote) =
                        TierResolver(
                            p,
                            snapshot.folderNotes + (folder to note),
                            context.today(),
                        ).folderTier(folder)
                    tier(lost) to tier(lost.copy(lostName = null))
                } ?: (null to null)
            if (tierBefore != null && tierAfter != null && context.looser(tierAfter, tierBefore)) {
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

internal fun Proposal.checkCreateFolder(op: CreateFolder) {
    val path = op.path.trim('/')
    val target = Location.of(path)
    val parent = path.substringBeforeLast('/', "")
    val name = folderName(path)
    val number = target.number
    // A Johnny.Decimal number names one folder in the vault.
    val taken = number?.let { context.folders.numbered(it, createdFolders, removedFolders) }
    when {
        client -> refuse("only chiro and you create folders")
        target.zone != Location.Zone.VAULT ->
            refuse("\"$path\" is not in the vault's areas; the System area is chiro's")
        number == null || (target.level == "area" && target.area?.canonical != true) ->
            refuse("\"$name\" is no folder name chiro makes there; ${namingHint(path)}")
        folderNameProblem(name) != null -> refuse("${folderNameProblem(name)}")
        folderThere(path) || (path !in removedFolders && root.resolve(path).exists()) ->
            refuse("\"$path\" already exists")
        parent.isNotEmpty() && !folderThere(parent) ->
            refuse("${if (target.level == "id") "category" else "area"} \"$parent\" does not exist")
        taken != null -> refuse("$number is ${folderName(taken)} already; one number names one folder")
        op.tier != null && policies?.isKnown(op.tier) == false -> refuse("unknown tier \"${op.tier}\"")
        else -> {
            createdFolders += path
            removedFolders -= path
            createdNotes[path] = FolderNote(path, folderNote(op.tier))
            // Without a tier of its own it inherits: say where that lands.
            val tier = policies?.let { planResolver()!!.folderTier(path) }
            if (tier != null && policies != null && context.looser(tier, policies.defaultTier)) {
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

internal fun Proposal.checkRemoveFolder(op: RemoveFolder) {
    val path = op.path.trim('/')
    val place = Location.of(path)
    val dir = root.resolve(path)
    val name = folderName(path)
    when {
        client -> refuse("only chiro and you remove folders")
        // An empty area, category or ID folder; the System area is chiro's.
        place.number == null -> refuse("\"$name\" is not an area, a category or an ID folder; only those are deleted")
        !folderThere(path) || path in createdFolders || !dir.isDirectory() -> refuse("\"$path\" does not exist")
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
                    refuse(
                        "$name still holds ${plural(documents, "document")}; " +
                            "move $them to another folder or put $them in the trash first",
                    )
                }
                folders.isNotEmpty() -> {
                    val them = if (folders.size == 1) "it" else "them"
                    refuse(
                        "$name still holds " +
                            "${folders.joinToString { it.trimEnd('/') }}; delete $them first",
                    )
                }
                others.isNotEmpty() -> {
                    val (are, them) = if (others.size == 1) "is" to "it" else "are" to "them"
                    refuse(
                        "$name holds ${others.joinToString()}, which $are no document; " +
                            "move $them out first",
                    )
                }
                else -> {
                    val notePath = "$path/$note"
                    val hasNote = dir.resolve(note).isRegularFile()
                    pin(notePath)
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

internal fun Proposal.checkRestoreFolder(op: RestoreFolder) {
    val path = op.path.trim('/')
    val place = Location.of(path)
    val parent = path.substringBeforeLast('/', "")
    val name = folderName(path)
    val note = op.from?.let { entry -> snapshot.trashedFolderNotes.firstOrNull { it.entry == entry } }
    val number = place.number
    val taken = number?.let { context.folders.numbered(it, createdFolders, removedFolders) }
    when {
        client -> refuse("only chiro and you restore folders")
        number == null -> refuse("\"$path\" is not an area, a category or an ID folder name")
        folderThere(path) || (path !in removedFolders && root.resolve(path).exists()) ->
            refuse("\"$path\" already exists")
        parent.isNotEmpty() && !folderThere(parent) ->
            refuse("${if (place.level == "id") "category" else "area"} \"$parent\" does not exist")
        // A Johnny.Decimal number names one folder in the vault.
        taken != null -> refuse("$number is ${folderName(taken)} now; one number names one folder")
        op.from != null && note == null -> refuse("the folder note of $name is no longer in the trash")
        note != null && note.number != number ->
            refuse(
                "trash entry ${op.from} holds the folder note of " +
                    folderName(note.folder),
            )
        else -> {
            note?.let { pin(it.path) }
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
                    if (note != null) {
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

internal fun Proposal.checkRenameFolder(op: RenameFolder) {
    val path = op.path.trim('/')
    val place = Location.of(path)
    val dir = root.resolve(path)
    val old = folderName(path)
    val parent = path.substringBeforeLast('/', "")
    val renamed = if (parent.isEmpty()) op.name else "$parent/${op.name}"
    val after = Location.of(renamed)
    when {
        client -> refuse("only chiro and you rename folders")
        place.number == null -> refuse("\"$old\" is not an area, a category or an ID folder")
        !folderThere(path) || path in createdFolders || !dir.isDirectory() -> refuse("\"$path\" does not exist")
        folderNameProblem(op.name) != null -> refuse("${folderNameProblem(op.name)}")
        // Another number in the same category, the same text after it.
        op.renumber && renumberProblem(path, op.name) != null -> refuse("${renumberProblem(path, op.name)}")
        // Only the text after the number changes; the number names the folder.
        !op.renumber &&
            (
                '/' in op.name ||
                    after.number != place.number ||
                    (after.level == "area" && after.area?.canonical != true)
            ) ->
            refuse(
                "\"${op.name}\" is not ${place.number} and a name; a folder keeps its " +
                    "number when it is renamed",
            )
        op.name == old -> refuse("$old has that name already")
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
                clash != null -> refuse("\"${clash.name}\" already exists")
                noteClash -> refuse("$old holds a file named ${op.name}.md, which would become its folder note")
                else -> planRename(op, path, renamed)
            }
        }
    }
    if (reasons.isEmpty()) {
        createdFolders += renamed
        removedFolders += path
        renames += path to renamed
    }
}

/** What renaming [path] to [renamed] does: its effect, what it is planned against, a looser tier. */
private fun Proposal.planRename(
    op: RenameFolder,
    path: String,
    renamed: String,
) {
    val old = folderName(path)
    val inside = { folder: String -> folder == path || folder.startsWith("$path/") }

    fun moved(folder: String) = renamed + folder.removePrefix(path)

    // Its folder note under the old name and none under the new one, and the notes below, whose tiers
    // it was planned with. Not the documents: whatever they hold, they move with the folder.
    pin("$path/$old.md")
    if (!op.name.equals(old, ignoreCase = true)) pinAbsent("$renamed/${op.name}.md")
    snapshot.folderNotes.values
        .filter { inside(it.folder) }
        .forEach { pin(it.path) }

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
            TierResolver(p, notes, context.today())
        }
    val loosened = mutableListOf<Triple<Document, String, String>>()
    for ((id, doc) in documents) {
        val after = relocate(doc, moved(doc.location.folder), doc.fileName)
        current[id] = after
        if (resolverBefore != null && resolverAfter != null) {
            val tierBefore = resolverBefore.resolve(doc).effective
            val tierAfter = resolverAfter.resolve(after).effective
            if (context.looser(tierAfter, tierBefore)) loosened += Triple(doc, tierBefore, tierAfter)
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

/**
 * Why the ID folder [path] cannot take [name] as its renumbered name: it must be an
 * ID folder, the new number one of its category that no folder has, as the plan's earlier
 * operations leave them, and the text after the number the same. Null when it can.
 */
private fun Proposal.renumberProblem(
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
        context.folders.numbered(after.code, createdFolders, removedFolders) != null ->
            "${after.code} is taken; one number names one folder"
        else -> null
    }
}
