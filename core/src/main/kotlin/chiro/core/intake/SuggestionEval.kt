package chiro.core.intake

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/** [Importer.evaluate]: how often the suggestion puts a file where it really goes. */
data class SuggestionEval(
    /** Files whose folder is certain. */
    val known: Int,
    /** Of those, files without enough text to suggest from (scans without OCR, mostly). */
    val withoutText: Int,
    /** The source folder's category is known, as for a file lying loose in a category. */
    val hinted: Score,
    /** Nothing is known but the text, as for a file outside the Johnny.Decimal tree. */
    val blind: Score,
    /** The vault's folders the files could go to. */
    val folders: List<String> = emptyList(),
    /** Each file with a known folder and the chain's suggestions for it: to score another classifier on them. */
    val cases: List<Case> = emptyList(),
    /** Every known file, scans included, with and without the cloud classifier. */
    val variants: List<Variant> = emptyList(),
) {
    /** One way of suggesting, scored on every file with a known folder. */
    data class Variant(
        val label: String,
        val files: Int,
        val right: Int,
        val withText: Int,
        val withTextRight: Int,
        /** Against the chain alone with the same hint: picks changed, of those now right, of those now wrong. */
        val changed: Int = 0,
        val fixed: Int = 0,
        val broke: Int = 0,
    )

    /**
     * Writes [folders] (`folders.json`) and [cases] (`cases.jsonl`: file, text head, target, the
     * suggestion and its alternatives) into [dir], for measuring another classifier on the same
     * files. They hold the documents' text: keep them out of git.
     */
    fun export(dir: Path) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("folders.json"), JsonArray(folders.map { JsonPrimitive(it) }).toString())
        Files.writeString(
            dir.resolve("cases.jsonl"),
            cases.joinToString("\n", postfix = "\n") { c ->
                buildJsonObject {
                    put("relative", c.relative)
                    put("file", c.fileName)
                    put("head", c.text.take(EXPORT_HEAD))
                    put("has_text", c.text.length >= MIN_TEXT)
                    put("target", c.target)
                    put("suggested", c.suggestion.folder)
                    put("new", c.suggestion.newFolder)
                    put("suggested_hinted", c.hinted.folder)
                    put("new_hinted", c.hinted.newFolder)
                    put("alternatives", JsonArray(c.suggestion.alternatives.map { JsonPrimitive(it) }))
                }.toString()
            },
        )
    }

    class Case(
        val relative: String,
        val fileName: String,
        val text: String,
        /** Where the file really goes. */
        val target: String,
        /** Knowing nothing but the file. */
        val suggestion: FilingSuggestion,
        /** Knowing the file's category. */
        val hinted: FilingSuggestion,
    )

    class Score {
        var files = 0
            private set

        /** The suggestion is the file's own, existing folder. */
        var folderRight = 0
            private set

        /** Files whose folder holds other files too: the folder can be learned. */
        var recurring = 0
            private set
        var recurringRight = 0
            private set
        var categoryRight = 0
            private set

        /** Suggested a new ID; right only by category. */
        var newFolder = 0
            private set
        var noFolder = 0
            private set
        val misses = mutableListOf<String>()

        internal fun add(
            relative: String,
            target: String,
            s: FilingSuggestion,
            recurring: Boolean,
        ) {
            files++
            if (recurring) this.recurring++
            val category = { folder: String -> folder.split('/').take(2).joinToString("/") }
            when {
                s.folder == null -> noFolder++
                s.newFolder -> newFolder++
            }
            if (s.folder == target && !s.newFolder) {
                folderRight++
                if (recurring) recurringRight++
            } else {
                misses += "$relative -> ${s.folder ?: "nothing"}${if (s.newFolder) " (new)" else ""}"
            }
            if (s.folder != null && category(s.folder) == category(target)) categoryRight++
        }
    }

    companion object {
        /** How much of a held-out file's text an export carries: what a small local model reads. */
        const val EXPORT_HEAD = 2000

        /** Fewer characters than this are a scan without a text layer, not a text to learn from. */
        const val MIN_TEXT = 200
    }
}
