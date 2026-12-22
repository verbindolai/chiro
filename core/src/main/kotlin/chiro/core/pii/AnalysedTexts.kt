package chiro.core.pii

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Per document, which texts its last finished PII analysis covered (`.chiro/pii/checked/<id>`).
 * [PiiStore] keeps an analysis by the hash of its text, so documents with the same text, such as
 * an empty `## Notes`, share one. This says who needs it: an analysis goes only when no
 * document names its text any more, and a document that misses one is analysed again.
 *
 * A file has a line each for [Entry.key] and [Entry.content], then one per text. One without
 * texts, as chiro wrote them before, counts as none: its document is read once more.
 */
class AnalysedTexts(
    private val dir: Path,
) {
    data class Entry(
        /** What the analysis depended on, tier and detector included; the same key means nothing to do. */
        val key: String,
        /** The document's content alone: while it is the same, the document still has these texts. */
        val content: String,
        /** The hash of each text ([PiiStore.sha256]). */
        val texts: Set<String>,
    )

    fun get(id: String): Entry? {
        val lines = runCatching { dir.resolve(id).readLines() }.getOrNull()?.filter { it.isNotBlank() } ?: return null
        return if (lines.size < 3) null else Entry(lines[0], lines[1], lines.drop(2).toSet())
    }

    fun put(
        id: String,
        entry: Entry,
    ) {
        Files.createDirectories(dir)
        val tmp = dir.resolve(".$id.tmp")
        tmp.writeText((listOf(entry.key, entry.content) + entry.texts).joinToString("\n"))
        Files.move(tmp, dir.resolve(id), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun remove(id: String) {
        dir.resolve(id).deleteIfExists()
    }

    /** The documents with an entry. */
    fun ids(): List<String> =
        if (!dir.isDirectory()) {
            emptyList()
        } else {
            dir.listDirectoryEntries().map { it.name }.filter {
                !it.startsWith(
                    ".",
                )
            }
        }

    /** Every text some document needs, by its hash. */
    fun needed(): Set<String> = ids().flatMapTo(mutableSetOf()) { get(it)?.texts.orEmpty() }

    companion object {
        fun of(vault: Path): AnalysedTexts = AnalysedTexts(vault.resolve(".chiro").resolve("pii").resolve("checked"))
    }
}
