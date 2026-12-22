package chiro.core.encryption

import chiro.core.gateway.DocumentText
import chiro.core.pii.AnalysedTexts
import chiro.core.pii.PiiStore
import chiro.core.vault.Document
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * What chiro's cache (`.chiro/`) holds of one document's content: the text it read from it, its
 * thumbnails, OCR results that wait, what the PII and injection checks kept of its text, and the
 * texts a model was sent that had some of it ([SentTexts]). When the document is encrypted, all
 * of it goes: a cache that still held the text would make the encrypted file pointless.
 *
 * [of] is asked while the file is still readable, since some of it is kept by the hash of the
 * text; [remove] runs once the plan has encrypted the file. The search index and its embeddings
 * are not here: the index is rebuilt after every change, without this document's text, and
 * drops the vectors no document's text has any more.
 */
class Traces private constructor(
    private val files: List<Path>,
    /** The PII analyses of its texts, by the hash of the text: another document may have the same text. */
    private val analyses: Map<String, Path>,
    private val analysed: AnalysedTexts,
) {
    /**
     * Deletes them; a file that cannot be deleted is left for the next full scan's pruning. An
     * analysis another document still needs stays: that document has the same text in the clear,
     * and without the analysis no client would get it. The document's own entry is among [files]
     * and goes first, so of several documents encrypted together the last one takes it along.
     */
    fun remove() {
        files.forEach { runCatching { it.deleteIfExists() } }
        if (analyses.isEmpty()) return
        val needed = runCatching { analysed.needed() }.getOrDefault(emptySet())
        (analyses - needed).values.forEach { runCatching { it.deleteIfExists() } }
    }

    companion object {
        fun of(
            root: Path,
            document: Document,
            sha256: String,
            sent: SentTexts? = null,
        ): Traces {
            val cache = root.resolve(".chiro")
            val files = mutableListOf<Path>()

            fun named(
                dir: String,
                keep: (String) -> Boolean,
            ) {
                val folder = cache.resolve(dir)
                if (!folder.isDirectory()) return
                files +=
                    runCatching { folder.listDirectoryEntries() }.getOrDefault(emptyList()).filter { keep(it.name) }
            }
            // The PDF's text and the pictures of its pages, by the file's hash.
            named("text") { it.startsWith("$sha256-") }
            named("thumbs") { it.startsWith("$sha256-") }
            named("ocr") { it.startsWith("$sha256.") }
            // What the checks kept, by the hash of each piece of text they read.
            val texts = runCatching { DocumentText(root).segments(document) }.getOrDefault(emptyList())
            val analyses = mutableMapOf<String, Path>()
            for (text in texts.filter { it.isNotBlank() }) {
                val key = PiiStore.sha256(text)
                analyses[key] = cache.resolve("pii").resolve("$key.json")
                files.add(cache.resolve("injection").resolve("$key.json"))
            }
            document.meta.id?.let { id ->
                sent?.let { files += it.of(id) }
                files.add(cache.resolve("pii").resolve("checked").resolve(id))
                files.add(cache.resolve("injection").resolve("checked").resolve(id))
                files.add(cache.resolve("injection").resolve("flagged").resolve(id))
            }
            return Traces(
                files.filter { Files.exists(it) },
                analyses.filterValues { Files.exists(it) },
                AnalysedTexts.of(root),
            )
        }
    }
}
