package chiro.core.plan

import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.NotesMeta

/**
 * A folder note is the owner's text: going to the trash and back changes only the
 * `trashed_*` lines; every other line stays as it was, quotes and comments included.
 */
internal object FolderNoteText {
    private val BOM = Char(0xFEFF).toString()

    /** [text] with [keys] as the last lines of its frontmatter; a note without one gets one. */
    fun withTrashKeys(
        text: String,
        keys: Map<String, String>,
    ): String {
        val lines = keys.entries.joinToString("") { (k, v) -> "$k: ${FrontmatterWriter.scalar(v)}\n" }
        val normalized = text.removePrefix(BOM).replace("\r\n", "\n")
        val end = end(normalized) ?: return "---\nchiro: 0\n$lines---\n$normalized"
        return normalized.substring(0, end + 1) + lines + normalized.substring(end + 1)
    }

    /** [text] without the `trashed_*` lines [withTrashKeys] added. */
    fun withoutTrashKeys(text: String): String {
        val normalized = text.removePrefix(BOM).replace("\r\n", "\n")
        val end = end(normalized) ?: return normalized
        val kept =
            normalized
                .substring(4, end + 1)
                .lines()
                .dropLast(1)
                .filterNot { line -> NotesMeta.TRASH_KEYS.any { line.startsWith("$it:") } }
        return "---\n" + kept.joinToString("") { "$it\n" } + normalized.substring(end + 1)
    }

    /**
     * [text] with the first line of its body `# [new]` when it is `# [old]`, the heading chiro writes
     * into a new folder's note; any other text stays as it is, line endings included.
     */
    fun withHeading(
        text: String,
        old: String,
        new: String,
    ): String {
        val lines = text.split("\n")
        var i = 0
        if (lines.first().removePrefix(BOM).trimEnd('\r') == "---") {
            i = 1
            while (i < lines.size && lines[i].trimEnd('\r') != "---") i++
            if (i >= lines.size) return text
            i++
        }
        while (i < lines.size && lines[i].isBlank()) i++
        if (i >= lines.size || lines[i].removePrefix(BOM).trimEnd('\r') != "# $old") return text
        val line = lines[i]
        val retitled = line.substring(0, line.indexOf('#')) + "# $new" + (if (line.endsWith("\r")) "\r" else "")
        return (lines.take(i) + retitled + lines.drop(i + 1)).joinToString("\n")
    }

    /** Where the frontmatter's closing `---` line starts, less one: the newline before it. */
    private fun end(text: String): Int? {
        if (!text.startsWith("---\n")) return null
        return text.indexOf("\n---\n", startIndex = 3).takeIf { it >= 0 }
            ?: text.indexOf("\n---", startIndex = 3).takeIf { it >= 0 && it + 4 == text.length }
    }
}
