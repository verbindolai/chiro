package chiro.core.journal

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines

/** How one source did for one document; a `*_right` is left out where it suggested nothing. */
@Serializable
data class SourceResult(
    /** The number of the folder it suggested, such as `41.02`. */
    val folder: String? = null,
    @SerialName("new_folder") val newFolder: Boolean? = null,
    /** The number of the sealed area or category the classifier answered. */
    val within: String? = null,
    val similarity: Double? = null,
    /** The step of chiro's own logic that chose the folder. */
    val logic: String? = null,
    val model: String? = null,
    @SerialName("folder_right") val folderRight: Boolean? = null,
    @SerialName("category_right") val categoryRight: Boolean? = null,
    @SerialName("type_right") val typeRight: Boolean? = null,
    @SerialName("correspondent_right") val correspondentRight: Boolean? = null,
    @SerialName("title_right") val titleRight: Boolean? = null,
    @SerialName("date_right") val dateRight: Boolean? = null,
    /** Every tag it suggested was kept. */
    @SerialName("tags_right") val tagsRight: Boolean? = null,
)

/** One document filed from the inbox, and how each source's suggestion did. */
@Serializable
data class FilingRecord(
    val v: Int = 0,
    val ts: String = "",
    val doc: String,
    /** How it came in, without a client's id or a mirror's name. */
    val source: String? = null,
    /** chiro had text to read, not only a file name. */
    val text: Boolean? = null,
    /** The number of the folder the owner chose. */
    val folder: String? = null,
    /** That folder was there when the suggestion was made. */
    val existed: Boolean,
    val builtin: SourceResult? = null,
    val classifier: SourceResult? = null,
    /** What the owner's filing rules filled in, without which rule it was. */
    val rule: SourceResult? = null,
    /** The chiro version that made the suggestion. */
    val version: String? = null,
)

/**
 * One test of chiro's own logic on the filed documents: what it would suggest for each as if it were
 * new. Totals only: no document, folder or word.
 */
@Serializable
data class ArchiveTestRecord(
    val v: Int = 0,
    val ts: String = "",
    /** The chiro version tested. */
    val version: String,
    /** How many documents were tried. */
    val documents: Int,
    /** For how many it suggested the folder they lie in. */
    val right: Int,
    /** For how many at least the category was right. */
    @SerialName("category_right") val categoryRight: Int,
    /** Documents not tried: no text chiro may read, or alone in their folder. */
    @SerialName("left_out") val leftOut: Int,
    /** By the step of chiro's own logic that chose the folder: tried and right. */
    val logic: Map<String, Tally> = emptyMap(),
)

/** So many right [of] so many. */
@Serializable
data class Tally(
    val right: Int = 0,
    val of: Int = 0,
) {
    /** With one more; null, where nothing was suggested, does not count. */
    operator fun plus(right: Boolean?): Tally =
        if (right == null) this else Tally(this.right + if (right) 1 else 0, of + 1)
}

/**
 * How good the suggestions were: append-only JSON Lines in `01 Chiro/results/`, one file per UTC
 * month. It holds numbers, never a document's words, and no client, model or mirror reads it.
 */
class FilingLog(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Synchronized
    fun append(records: List<FilingRecord>) {
        if (records.isEmpty()) return
        val now = clock.instant()
        val ts = DateTimeFormatter.ISO_INSTANT.format(now)
        write(
            dir.resolve("${MONTH.format(now)}.jsonl"),
            records.map { json.encodeToString(FilingRecord.serializer(), it.copy(ts = ts)) },
        )
    }

    /** Adds the result of a test on the archive. */
    @Synchronized
    fun append(test: ArchiveTestRecord) {
        val written = test.copy(ts = DateTimeFormatter.ISO_INSTANT.format(clock.instant()))
        write(dir.resolve(TESTS), listOf(json.encodeToString(ArchiveTestRecord.serializer(), written)))
    }

    private fun write(
        file: Path,
        lines: List<String>,
    ) {
        dir.createDirectories()
        val text = lines.joinToString("", prefix = if (torn(file)) "\n" else "") { "$it\n" }
        val options = arrayOf(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
        FileChannel.open(file, *options).use { channel ->
            val bytes = ByteBuffer.wrap(text.toByteArray())
            while (bytes.hasRemaining()) channel.write(bytes)
        }
    }

    /** Every record, oldest first; a line a crash cut off is skipped. */
    fun read(): List<FilingRecord> {
        if (!dir.exists()) return emptyList()
        return months().flatMap { lines(it, FilingRecord.serializer()) }
    }

    /** The tests on the archive, oldest first. */
    fun tests(): List<ArchiveTestRecord> = lines(dir.resolve(TESTS), ArchiveTestRecord.serializer())

    /** Deletes every record and every test. */
    @Synchronized
    fun clear() {
        if (!dir.exists()) return
        months().forEach { it.deleteIfExists() }
        dir.resolve(TESTS).deleteIfExists()
    }

    private fun months(): List<Path> =
        dir.listDirectoryEntries("*.jsonl").filter { FILE.matches(it.name) }.sortedBy { it.name }

    private fun <T> lines(
        file: Path,
        serializer: KSerializer<T>,
    ): List<T> {
        if (!file.exists()) return emptyList()
        return file.readLines().filter { it.isNotBlank() }.mapNotNull {
            runCatching { json.decodeFromString(serializer, it) }.getOrNull()
        }
    }

    /** Whether the last line of [file] was cut off by a crash. */
    private fun torn(file: Path): Boolean {
        if (!file.exists() || Files.size(file) == 0L) return false
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            val last = ByteBuffer.allocate(1)
            channel.read(last, channel.size() - 1)
            return last.get(0) != '\n'.code.toByte()
        }
    }

    companion object {
        /** The tests on the archive, beside the months. */
        const val TESTS = "archive-tests.jsonl"

        private val FILE = Regex("""\d{4}-\d{2}\.jsonl""")
        private val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)
        private val json =
            Json {
                explicitNulls = false
                encodeDefaults = true
                ignoreUnknownKeys = true
            }
    }
}
