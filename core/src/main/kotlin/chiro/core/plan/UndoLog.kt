package chiro.core.plan

import chiro.core.journal.LogMarks
import chiro.core.util.DurableFile
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines

/** One applied plan with what undoes it (undo log). */
@Serializable
data class UndoRecord(
    val v: Int = 0,
    val ts: String,
    val plan: String,
    val by: String,
    val ops: List<Op>,
    /** In the order they must run to undo the plan. */
    val inverse: List<Op>,
    val before: Map<String, String>,
    /**
     * A document whose text the plan had replaced is encrypted, by this plan or a later one: that
     * text is in neither list (this log is a plain file), and the step that would put it back is
     * gone, so undoing the plan brings no earlier text back.
     */
    val redacted: Boolean = false,
    /**
     * The documents whose `edit_note` in this plan wrote the `## Notes` of a notes file and not a
     * Markdown document's own text: a file's, and a Markdown document's that was encrypted then.
     * Such notes stay readable beside an encrypted file, so they stay here too. Null in a record
     * without an `edit_note`, and in one written before records said this.
     */
    val notes: List<String>? = null,
) {
    /** The documents an operation here wrote text of, or would write it back: all [withoutTextOf] looks at. */
    fun written(): Set<String> =
        (ops + inverse).mapNotNullTo(mutableSetOf()) {
            when (it) {
                is CreateNote -> it.id
                is EditNote -> it.doc
                is Ocr -> it.doc
                is Unocr -> it.doc
                else -> null
            }
        }

    /**
     * This record without the text of the documents [of]: a note's body, an image's recognised
     * text. What the plan did stays readable, without the words; a step of [inverse] that would
     * write earlier text back goes, and the record says so ([redacted]). An `edit_note` that wrote
     * the `## Notes` of a notes file stays, since those stay readable beside the encrypted file
     * anyway: [notes] says which did; for a record without it, [files] does, those of [of] that
     * are files by their name. The same record when nothing of it changes.
     */
    fun withoutTextOf(
        of: Set<String>,
        files: Set<String> = emptySet(),
    ): UndoRecord {
        val readable = notes?.toSet() ?: files

        fun carries(op: Op): Boolean =
            when (op) {
                is CreateNote -> op.id in of && op.body.isNotEmpty()
                is EditNote -> op.doc in of && op.doc !in readable && op.body.isNotEmpty()
                is Ocr -> op.doc in of && !op.text.isNullOrEmpty()
                is Unocr -> op.doc in of && !op.text.isNullOrEmpty()
                else -> false
            }

        // A step that puts a Markdown document's text back as it was, even when that was none:
        // run today it would write over the `## Notes` of the encrypted document's notes file.
        fun writesBack(op: Op): Boolean = carries(op) || (op is EditNote && op.doc in of && op.doc !in readable)

        fun blank(op: Op): Op =
            when (op) {
                is CreateNote -> op.copy(body = "")
                is EditNote -> op.copy(body = "")
                is Ocr -> op.copy(text = "")
                is Unocr -> op.copy(text = "")
                else -> op
            }
        val lost = inverse.any(::writesBack)
        if (!lost && ops.none(::carries)) return this
        return copy(
            ops = ops.map { if (carries(it)) blank(it) else it },
            inverse = inverse.filterNot(::writesBack),
            redacted = redacted || lost,
        )
    }
}

/**
 * `01 Chiro/undo/YYYY-MM.jsonl`: one record per applied plan, added at the end. A record is
 * rewritten only to take out the text of a document that is encrypted ([redact]). With [marks],
 * that reads only the months that hold text of the document.
 */
class UndoLog(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val marks: LogMarks? = null,
) {
    @Synchronized
    fun append(record: UndoRecord) {
        dir.createDirectories()
        val file = dir.resolve("${MONTH.format(clock.instant())}.jsonl")
        val line = planJson.encodeToString(UndoRecord.serializer(), record) + "\n"
        Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
    }

    /**
     * Takes the text of the documents [of] out of every record written so far
     * ([UndoRecord.withoutTextOf], with [files] as there): they are encrypted now, and this log is
     * a plain file in the vault and in every backup of it. A month's file is rewritten only when a
     * record in it changes: under a temporary name, forced to the disk, then put in its place, so
     * a power cut leaves the month as it was or as it should be. Returns how many records changed.
     */
    @Synchronized
    fun redact(
        of: Set<String>,
        files: Set<String> = emptySet(),
    ): Int {
        if (of.isEmpty() || !dir.exists()) return 0
        var changed = 0
        for (file in dir.listDirectoryEntries("*.jsonl").sortedBy { it.name }) {
            if (marks?.mayHold(file, of) == false) continue
            val stamp = LogMarks.Stamp.of(file)
            val written = mutableSetOf<String>()
            var readAll = true
            var touched = false
            val lines =
                file.readLines().map { line ->
                    // Only the operations that carry text have these keys: most lines are not parsed.
                    if (TEXT_KEYS.none { it in line }) return@map line
                    val record = runCatching { planJson.decodeFromString(UndoRecord.serializer(), line) }.getOrNull()
                    if (record == null) {
                        readAll = false
                        return@map line
                    }
                    written += record.written()
                    val without = record.withoutTextOf(of, files)
                    if (without === record) return@map line
                    touched = true
                    changed++
                    planJson.encodeToString(UndoRecord.serializer(), without)
                }
            if (touched) DurableFile.replace(file, lines.joinToString("\n", postfix = "\n"))
            // A line chiro could not read may hold anything: such a month is read every time.
            marks?.note(file, (if (touched) LogMarks.Stamp.of(file) else stamp).takeIf { readAll }, written)
        }
        return changed
    }

    fun find(planId: String): UndoRecord? = all().lastOrNull { it.plan == planId }

    fun all(): List<UndoRecord> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir.listDirectoryEntries("*.jsonl").sortedBy { it.name }.flatMap { file ->
                file.readLines().filter { it.isNotBlank() }.mapNotNull {
                    runCatching { planJson.decodeFromString(UndoRecord.serializer(), it) }.getOrNull()
                }
            }
        }

    companion object {
        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)

        /** The JSON keys of the text an operation carries. */
        private val TEXT_KEYS = listOf("\"body\"", "\"text\"")
    }
}

/** Plans waiting for review, in `.chiro/plans/` (a cache: a lost plan is the same as an expired one). */
class PlanStore(
    private val dir: Path,
) {
    fun save(plan: Plan) {
        dir.createDirectories()
        dir.resolve("${plan.id}.json").toFile().writeText(planJson.encodeToString(Plan.serializer(), plan))
    }

    fun load(id: String): Plan? =
        dir
            .resolve("$id.json")
            .takeIf {
                it.exists()
            }?.let { planJson.decodeFromString(Plan.serializer(), it.toFile().readText()) }

    fun delete(id: String) {
        dir.resolve("$id.json").toFile().delete()
    }

    fun pending(): List<Plan> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir.listDirectoryEntries("*.json").mapNotNull {
                runCatching { load(it.name.removeSuffix(".json")) }.getOrNull()
            }
        }
}
