package chiro.core.plan

import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

// What [Proposal] checks for the operations that bring a file in or keep its notes file in step.

internal fun Proposal.checkAdopt(op: Adopt) {
    val zone = Location.of(op.path.substringBeforeLast('/', "")).zone
    when {
        client -> refuse("only chiro and you adopt files")
        !root.resolve(op.path).exists() -> refuse("${op.path} does not exist")
        root.resolve("${op.path}.md").exists() -> refuse("${op.path} already has a notes file")
        zone == Location.Zone.SYSTEM || zone == Location.Zone.TRASH -> refuse("${op.path} is not in the vault")
        else -> {
            pin(op.path)
            pinAbsent("${op.path}.md")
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

internal fun Proposal.checkImportFile(op: ImportFile) {
    val source = Path.of(op.source).toAbsolutePath().normalize()
    val folder = op.folder.trim('/')
    when {
        client -> refuse("only chiro and you import files")
        !Files.isRegularFile(source) -> refuse("${op.source} is not a file")
        source.startsWith(root.toAbsolutePath().normalize()) -> refuse("${op.source} is already in the vault")
        !isFilingTarget(Location.of(folder)) -> refuse("\"$folder\" is not an ID folder")
        !folderThere(folder) -> refuse("\"$folder\" does not exist")
        else -> {
            nameProblem(op.name, op.name)?.let { refuse(it) }
            pin(source.toString())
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

internal fun Proposal.checkUnadopt(op: Unadopt) {
    val doc = document(op.doc) ?: return
    if (client) refuse("only chiro and you remove notes files")
    if (doc.encrypted) refuse("${doc.fileName} is encrypted; decrypt it first")
    if (doc.kind != Document.Kind.FILE) {
        refuse("${doc.fileName} has no separate notes file")
    }
    effects += Effect(index, op.doc, "remove the notes file of ${doc.fileName}")
}

internal fun Proposal.checkPairNotes(op: PairNotes) {
    val data = context.frontmatterAt(op.notes)
    val folder = op.to.substringBeforeLast('/', "")
    val zones =
        listOf(Location.of(folder).zone, Location.of(op.notes.substringBeforeLast('/', "")).zone)
    when {
        client -> refuse("only chiro and you pair notes files")
        data == null -> refuse("${op.notes} is not a notes file")
        data["id"] != op.doc -> refuse("${op.notes} is not the notes file of ${op.doc}")
        byId.containsKey(op.doc) -> refuse("${op.doc} is paired with a document already")
        zones.any { it == Location.Zone.SYSTEM || it == Location.Zone.TRASH } ->
            refuse("only notes files and documents outside the trash are paired")
        !root.resolve(op.to).isRegularFile() -> refuse("${op.to} does not exist")
        root.resolve("${op.to}.md").exists() -> refuse("${op.to} has a notes file already")
        VaultScanner.sha256(root.resolve(op.to)) != data["sha256"] ->
            refuse("${op.to} is not the file ${op.notes} names by its sha256")
        else -> {
            pin(op.notes)
            pin(op.to)
            pinAbsent("${op.to}.md")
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

internal fun Proposal.checkNewId(op: NewId) {
    val data = context.frontmatterAt(op.notes)
    when {
        client -> refuse("only chiro and you give a document a new id")
        data == null -> refuse("${op.notes} has no frontmatter")
        data["id"] != op.from -> refuse("${op.notes} does not have the id ${op.from}")
        else -> {
            pin(op.notes)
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

internal fun Proposal.checkAcceptEdit(op: AcceptEdit) {
    val doc = document(op.doc) ?: return
    when {
        client -> refuse("only chiro and you accept an outside edit")
        doc.encrypted ->
            refuse(
                "${doc.fileName} is encrypted, so chiro cannot tell what changed in " +
                    "it; bring the file back from a backup",
            )
        doc.kind != Document.Kind.FILE || doc.notesPath == null ->
            refuse("${doc.fileName} has no notes file that keeps its hash")
        context.hashOrAbsent(doc.path) != op.sha256 -> refuse("${doc.fileName} changed again")
        op.flags.any { it !in Flags.ALL } -> refuse("unknown flags ${op.flags - Flags.ALL.toSet()}")
        else -> {
            val flags = if (op.flags.isEmpty()) "" else "; flags ${op.flags.joinToString()}"
            effects +=
                Effect(index, op.doc, "accept the outside edit of ${doc.fileName}$flags", to = doc.path)
        }
    }
}
