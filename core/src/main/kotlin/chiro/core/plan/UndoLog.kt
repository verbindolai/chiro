package chiro.core.plan

import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
) {
    /**
     * This record without the text of the documents [of]: a note's body, an image's recognised
     * text. What the plan did stays readable, without the words; a step of [inverse] that would
     * write earlier text back goes, and the record says so ([redacted]). [notesOnly] are those of
     * [of] that are files: an `edit_note` of theirs wrote the `## Notes` of a notes file, which
     * stays readable beside the encrypted file anyway. The same record when it carries none.
     */
    fun withoutTextOf(
        of: Set<String>,
        notesOnly: Set<String> = emptySet(),
    ): UndoRecord {
        fun carries(op: Op): Boolean =
            when (op) {
                is CreateNote -> op.id in of && op.body.isNotEmpty()
                is EditNote -> op.doc in of && op.doc !in notesOnly && op.body.isNotEmpty()
                is Ocr -> op.doc in of && !op.text.isNullOrEmpty()
                is Unocr -> op.doc in of && !op.text.isNullOrEmpty()
                else -> false
            }

        fun blank(op: Op): Op =
            when (op) {
                is CreateNote -> op.copy(body = "")
                is EditNote -> op.copy(body = "")
                is Ocr -> op.copy(text = "")
                is Unocr -> op.copy(text = "")
                else -> op
            }
        val lost = inverse.any(::carries)
        if (!lost && ops.none(::carries)) return this
        return copy(
            ops = ops.map { if (carries(it)) blank(it) else it },
            inverse = inverse.filterNot(::carries),
            redacted = redacted || lost,
        )
    }
}

/** `01 Chiro/undo/YYYY-MM.jsonl`: append-only, one record per applied plan. */
class UndoLog(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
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
     * ([UndoRecord.withoutTextOf]): they are encrypted now, and this log is a plain file in the
     * vault and in every backup of it. A month's file is rewritten only when a record in it
     * changes, under a temporary name first. Returns how many records changed.
     */
    @Synchronized
    fun redact(
        of: Set<String>,
        notesOnly: Set<String> = emptySet(),
    ): Int {
        if (of.isEmpty() || !dir.exists()) return 0
        var changed = 0
        for (file in dir.listDirectoryEntries("*.jsonl").sortedBy { it.name }) {
            var touched = false
            val lines =
                file.readLines().map { line ->
                    // Only the operations that carry text have these keys: most lines are not parsed.
                    if (TEXT_KEYS.none { it in line }) return@map line
                    val record =
                        runCatching { planJson.decodeFromString(UndoRecord.serializer(), line) }.getOrNull()
                            ?: return@map line
                    val without = record.withoutTextOf(of, notesOnly)
                    if (without === record) return@map line
                    touched = true
                    changed++
                    planJson.encodeToString(UndoRecord.serializer(), without)
                }
            if (!touched) continue
            val temp = file.resolveSibling(".${file.name}.tmp")
            Files.writeString(temp, lines.joinToString("\n", postfix = "\n"))
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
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
