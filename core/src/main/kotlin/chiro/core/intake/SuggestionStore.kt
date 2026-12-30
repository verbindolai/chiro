package chiro.core.intake

import chiro.core.BuildInfo
import chiro.core.util.DurableFile
import chiro.core.util.Ulid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** What one source, chiro's own logic or the cloud classifier, suggested for an inbox document. */
@Serializable
data class Said(
    val folder: String? = null,
    /** [folder] did not exist yet. */
    val newFolder: Boolean = false,
    /** The sealed area or category the classifier answered, in which chiro picked [folder]. */
    val within: String? = null,
    val type: String? = null,
    val correspondent: String? = null,
    val title: String? = null,
    val date: String? = null,
    val tags: List<String> = emptyList(),
    /** How similar the nearest filed document was, 0..1; null where nothing was compared. */
    val similarity: Double? = null,
    /** Which step of chiro's own logic chose [folder] ([Logic]). */
    val logic: Logic? = null,
    /** The classifier's model. */
    val model: String? = null,
)

/** Each source's own suggestion for one document, before one took another's place. */
@Serializable
data class KeptSuggestion(
    /** When it was made, as an ISO instant. */
    val at: String,
    /** The chiro version that made it. */
    val version: String,
    /** chiro had text to read, not only a file name. */
    val text: Boolean,
    val builtin: Said,
    val classifier: Said? = null,
) {
    companion object {
        fun of(
            s: FilingSuggestion,
            now: Instant,
        ) = KeptSuggestion(
            at = now.toString(),
            version = BuildInfo.version,
            text = s.fromText,
            builtin =
                Said(
                    folder = s.folder,
                    newFolder = s.newFolder,
                    type = s.type,
                    correspondent = s.correspondent,
                    title = s.title,
                    date = s.date?.toString(),
                    tags = s.tags,
                    similarity = s.confidence,
                    logic = s.logic,
                ),
        )
    }
}

/**
 * The [KeptSuggestion]s of the inbox's documents, one small file each in the cache, so that filing
 * can tell which source was right after the classifier has replaced chiro's own pick. A cache:
 * losing it costs a few records their sources, never a filing, so nothing here throws.
 */
class SuggestionStore(
    private val dir: Path,
) {
    private val logger = System.getLogger("chiro.intake")

    fun get(id: String): KeptSuggestion? =
        quietly {
            file(id)?.takeIf { it.exists() }?.let { json.decodeFromString(KeptSuggestion.serializer(), it.readText()) }
        }

    fun put(
        id: String,
        kept: KeptSuggestion,
    ) {
        quietly {
            val file = file(id) ?: return@quietly
            dir.createDirectories()
            DurableFile.replace(file, json.encodeToString(KeptSuggestion.serializer(), kept))
        }
    }

    /** Adds what the classifier [said] for [id], if chiro's own suggestion is there. */
    @Synchronized
    fun classified(
        id: String,
        said: Said,
    ) {
        get(id)?.let { put(id, it.copy(classifier = said)) }
    }

    fun forget(id: String) {
        quietly { file(id)?.deleteIfExists() }
    }

    /**
     * Removes the files of [encrypted] documents, and of documents outside the inbox after
     * [KEEP]: until then a filing can be undone and done again.
     */
    fun prune(
        inbox: Set<String>,
        encrypted: Set<String>,
        now: Instant,
    ) {
        quietly {
            if (!dir.isDirectory()) return@quietly
            for (file in dir.listDirectoryEntries("*.json")) {
                val id = file.name.removeSuffix(".json")
                val old = Files.getLastModifiedTime(file).toInstant().isBefore(now.minus(KEEP))
                if (id in encrypted || (id !in inbox && old)) file.deleteIfExists()
            }
        }
    }

    private fun file(id: String): Path? = id.takeIf { Ulid.PATTERN.matches(it) }?.let { dir.resolve("$it.json") }

    private fun <T> quietly(block: () -> T?): T? =
        try {
            block()
        } catch (e: Exception) {
            // The kind of failure only: a message could hold what the file does.
            logger.log(System.Logger.Level.WARNING, "a kept suggestion was skipped: ${e.javaClass.simpleName}")
            null
        }

    private companion object {
        val KEEP: Duration = Duration.ofDays(30)
        val json =
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
    }
}
