package chiro.core.filing

import chiro.core.intake.Suggester
import chiro.core.journal.Tally
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.util.SortedMap

/**
 * Tries chiro's own logic on the filed documents of a vault: for each, what it would suggest if the
 * document were new and not yet filed, against the folder it lies in. For whoever works on that
 * logic: two runs on the same vault show what a change to it did. It only reads the vault, asks no
 * model, and answers with totals. The owner's rules and the cloud classifier have no part in it.
 */
class ArchiveTest(
    private val vault: Path,
) {
    /** Totals only: no document, folder or word of one. */
    data class Totals(
        /** Tried, and for how many the suggested folder was the one they lie in. */
        val folder: Tally,
        /** The same for the category alone. */
        val category: Tally,
        /** Documents not tried: no text to read, or alone in their folder. */
        val leftOut: Int,
        /** [folder] by the step that chose it (`Logic.id`), or [NOTHING]. */
        val steps: SortedMap<String, Tally>,
    )

    fun run(): Totals {
        val snapshot = VaultScanner(vault, verifyHashes = false).scan()
        val examples = Suggester.examples(vault, snapshot)
        val names = Suggester.filed(snapshot).associate { it.meta.id!! to it.fileName }
        val inFolder = examples.groupingBy { it.folder }.eachCount()
        // Alone in its folder, nothing but the folder's name would be left to find it by.
        val tried = examples.filter { it.text.isNotBlank() && inFolder.getValue(it.folder) > 1 }
        val suggester = Suggester(Suggester.folders(snapshot), examples)
        var folder = Tally()
        var category = Tally()
        val steps = sortedMapOf<String, Tally>()
        for (example in tried) {
            // The name chiro gave the file says who sent it and what it is: a new document has none.
            val name = "scan." + names[example.id].orEmpty().substringAfterLast('.', "txt")
            val suggestion = suggester.suggest(example.text, name, exclude = example.id)
            suggester.release()
            val right = suggestion.folder == example.folder
            val suggested = suggestion.folder?.let { Location.of(it).category?.number }
            folder += right
            category += suggested != null && suggested == Location.of(example.folder).category?.number
            val step = suggestion.logic?.id ?: NOTHING
            steps[step] = (steps[step] ?: Tally()) + right
        }
        return Totals(folder, category, names.size - tried.size, steps)
    }

    companion object {
        /** In [Totals.steps]: no step chose a folder. */
        const val NOTHING = "none"
    }
}
