package chiro.core.plan

import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.text.Normalizer

// Names, paths and forms of a document as a plan leaves them: pure functions, nothing here reads the vault.

/** [doc] as `encrypt` leaves it: `<name>.age` with a notes file beside it, a Markdown document too. */
internal fun encryptedForm(doc: Document): Document {
    val path = doc.path + Document.AGE
    val raw =
        doc.meta.raw + mapOf("file" to path.substringAfterLast('/'), NotesMeta.ENCRYPTED to NotesMeta.ENCRYPTED_AGE)
    return doc.copy(path = path, notesPath = "$path.md", meta = NotesMeta(raw), kind = Document.Kind.FILE)
}

/** [doc] as `decrypt` leaves it: under its own name again, a Markdown document without a notes file. */
internal fun plainForm(doc: Document): Document {
    val path = doc.path.dropLast(doc.fileName.length) + doc.plainName
    val markdown = path.endsWith(".md", ignoreCase = true)
    val raw = doc.meta.raw - NotesMeta.ENCRYPTION_KEYS.toSet()
    return doc.copy(
        path = path,
        notesPath = if (markdown) path else "$path.md",
        meta = NotesMeta(if (markdown) raw - setOf("file", "sha256") else raw + ("file" to doc.plainName)),
        kind = if (markdown) Document.Kind.MARKDOWN else Document.Kind.FILE,
    )
}

/**
 * The file name a rename to [wanted] gives [doc]: an encrypted file keeps its `.age`. [wanted] may
 * have it already; the `.age` of a document that was an age file before chiro encrypted it is its own.
 */
internal fun nameFor(
    doc: Document,
    wanted: String,
) = if (doc.encrypted && !(wanted.endsWith(Document.AGE, ignoreCase = true) && whole(doc, wanted))) {
    wanted + Document.AGE
} else {
    wanted
}

/** Whether [name], without its last `.age`, ends as [doc] did before it was encrypted. */
private fun whole(
    doc: Document,
    name: String,
): Boolean {
    val own = doc.plainName.substringAfterLast('.', "")
    return Document.plainName(name).substringAfterLast('.', "").equals(own, ignoreCase = true)
}

internal fun relocate(
    doc: Document,
    folder: String,
    name: String,
): Document {
    val path = "$folder/$name"
    return doc.copy(
        path = path,
        notesPath =
            if (doc.kind == Document.Kind.FILE) {
                "$path.md"
            } else {
                path
            },
        location = Location.of(folder),
    )
}

internal fun filesOf(doc: Document): List<String> = listOfNotNull(doc.path, doc.notesPath?.takeIf { it != doc.path })

internal fun nameProblem(
    name: String,
    current: String,
): String? =
    when {
        name != Normalizer.normalize(name, Normalizer.Form.NFC) -> "\"$name\" is not Unicode NFC"
        name.any {
            it in "\\/:*?\"<>|#^[]" || it.code < 32
        } -> "\"$name\" contains a character file names may not have"
        name
            .substringBeforeLast(
                '.',
            ).length > VaultScanner.MAX_NAME -> "\"$name\" is longer than ${VaultScanner.MAX_NAME} characters"
        !name
            .substringAfterLast(
                '.',
                "",
            ).equals(
                current.substringAfterLast('.', ""),
                ignoreCase = true,
            ) -> "a rename cannot change the extension"
        name.trim(' ', '.') != name -> "\"$name\" starts or ends with a space or dot"
        else -> null
    }

/** Why [name] cannot be a folder's name; null when it can. The rules of a document's name, without the extension. */
internal fun folderNameProblem(name: String): String? =
    when {
        name.isBlank() -> "a folder needs a name"
        name != Normalizer.normalize(name, Normalizer.Form.NFC) -> "\"$name\" is not Unicode NFC"
        name.any {
            it in "\\/:*?\"<>|#^[]" || it.code < 32
        } -> "\"$name\" contains a character folder names may not have"
        name.length > VaultScanner.MAX_NAME -> "\"$name\" is longer than ${VaultScanner.MAX_NAME} characters"
        name.trim(' ', '.') != name -> "\"$name\" starts or ends with a space or dot"
        else -> null
    }

/** How a folder at [path]'s level is named, for a refusal. */
internal fun namingHint(path: String): String {
    val parent = path.substringBeforeLast('/', "")
    val above = Location.of(parent)
    return when (path.count { it == '/' }) {
        0 -> "an area is named like \"40-49 Name\", from 10-19 to 90-99"
        1 ->
            above.area?.let { a ->
                "a category in ${folderName(
                    parent,
                )} is named like \"${a.digit}1 Name\", from ${a.digit}0 to ${a.digit}9"
            } ?: "a category goes in an area"
        2 ->
            above.category?.let { c ->
                val nn = "%02d".format(c.number)
                "an ID in ${folderName(parent)} is named like \"$nn.01 Name\", from $nn.01 to $nn.99"
            } ?: "an ID folder goes in a category"
        else -> "chiro makes areas, categories and ID folders only"
    }
}

internal fun sanitize(text: String): String {
    var base =
        Normalizer
            .normalize(text, Normalizer.Form.NFC)
            .map {
                if (it in "\\/:*?\"<>|#^[]" || it.code < 32) {
                    '-'
                } else {
                    it
                }
            }.joinToString("")
    base = base.trim(' ', '.')
    return if (base.length >
        VaultScanner.MAX_NAME
    ) {
        base.take(VaultScanner.MAX_NAME - 1).trimEnd(' ', '.', '-') + "…"
    } else {
        base
    }
}

internal fun folderName(path: String) = path.trimEnd('/').substringAfterLast('/')

/** The ID folder [path] is in, or is: its first three segments. */
internal fun idFolderOf(path: String) = path.split('/').take(3).joinToString("/")

internal fun isFilingTarget(target: Location) =
    (target.zone == Location.Zone.VAULT && target.id != null) || target.zone == Location.Zone.INBOX

/** A new folder note's frontmatter: `tier` only when one is chosen. */
internal fun folderNote(tier: String?): Map<String, Any?> =
    linkedMapOf<String, Any?>("chiro" to 0).apply { tier?.let { put("tier", it) } }

internal fun notesSection(body: String): String =
    body.substringAfter("## Notes\n", "").substringBefore("\n## ").trimEnd()

internal fun replaceNotesSection(
    text: String,
    notes: String,
): String {
    val marker = "## Notes\n"
    val start = text.indexOf(marker)
    if (start < 0) return text.trimEnd() + "\n\n$marker${notes.trim()}\n"
    val from = start + marker.length
    val end = text.indexOf("\n## ", from).let { if (it < 0) text.length else it + 1 }
    return text.substring(0, from) + notes.trim() + "\n" + (if (end < text.length) "\n" else "") +
        text.substring(end)
}

internal fun plural(
    n: Int,
    what: String,
) = if (n == 1) "1 $what" else "$n ${what}s"
