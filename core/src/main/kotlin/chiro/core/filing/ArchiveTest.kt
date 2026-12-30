package chiro.core.filing

import chiro.core.BuildInfo
import chiro.core.intake.Suggester
import chiro.core.journal.ArchiveTestRecord
import chiro.core.journal.Tally
import chiro.core.service.VaultService
import chiro.core.vault.Location

/**
 * Tries chiro's own logic on the filed documents: for each, what it would suggest if the document were
 * new and not yet filed, against the folder it lies in. It runs on the server with the texts chiro has
 * already read, asks no model, changes no document, and keeps totals only. The owner's rules and the
 * cloud classifier have no part in it, so two runs show what a new chiro version changed.
 */
class ArchiveTest(
    private val service: VaultService,
) {
    /** [progress] hears how many documents are done, of how many. It ends early when its thread is interrupted. */
    fun run(progress: (Int, Int) -> Unit = { _, _ -> }): ArchiveTestRecord {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        // Also the PDFs whose text only the background would read later.
        service.examples.refresh(snapshot)
        val examples = service.examples.of(snapshot)
        val names = Suggester.filed(snapshot).associate { it.meta.id!! to it.fileName }
        val inFolder = examples.groupingBy { it.folder }.eachCount()
        // Alone in its folder, nothing but the folder's name would be left to find it by.
        val tried = examples.filter { it.text.isNotBlank() && inFolder.getValue(it.folder) > 1 }
        val suggester = Suggester(Suggester.folders(snapshot), examples)
        var folders = Tally()
        var categories = Tally()
        val steps = sortedMapOf<String, Tally>()
        tried.forEachIndexed { i, example ->
            if (Thread.interrupted()) throw InterruptedException("the test was stopped")
            progress(i, tried.size)
            // The name chiro gave the file says who sent it and what it is: a new document has none.
            val name = "scan." + names[example.id].orEmpty().substringAfterLast('.', "txt")
            val suggestion = suggester.suggest(example.text, name, exclude = example.id)
            suggester.release()
            val right = suggestion.folder == example.folder
            val category = suggestion.folder?.let { Location.of(it).category?.number }
            folders += right
            categories += category != null && category == Location.of(example.folder).category?.number
            val step = suggestion.logic?.id ?: NOTHING
            steps[step] = (steps[step] ?: Tally()) + right
        }
        return ArchiveTestRecord(
            version = BuildInfo.version,
            documents = folders.of,
            right = folders.right,
            categoryRight = categories.right,
            leftOut = names.size - tried.size,
            logic = steps,
        )
    }

    companion object {
        /** In [ArchiveTestRecord.logic]: no step chose a folder. */
        const val NOTHING = "none"
    }
}
