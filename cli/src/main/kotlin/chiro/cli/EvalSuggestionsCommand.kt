package chiro.cli

import chiro.core.filing.ArchiveTest
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context

/**
 * `chiro eval-suggestions`: how often chiro's own logic would file a vault's documents where they
 * lie. Only reads the vault, takes no lock, and prints counts only, never a document or a folder.
 */
class EvalSuggestionsCommand : CliktCommand(name = "eval-suggestions") {
    override fun help(context: Context) =
        "For development: measure chiro's own filing suggestions on a vault's filed documents.\n\n" +
            "For each document, chiro suggests a folder as if it were new, and compares it with the one it lies in. " +
            "Without your filing rules and the cloud classifier. Counts only; the vault is only read."

    override val hiddenFromHelp = true

    private val vault by vaultArgument()

    override fun run() {
        val totals = ArchiveTest(vault).run()
        val tried = totals.folder.of
        val rows =
            listOf(
                "tried" to "$tried",
                "right folder" to "${totals.folder.right} of $tried",
                "right category" to "${totals.category.right} of $tried",
                "left out" to "${totals.leftOut} (no text, or alone in their folder)",
            )
        val steps = totals.steps.map { (step, tally) -> "  $step" to "${tally.right} of ${tally.of}" }
        val width = (rows + steps).maxOf { it.first.length }
        for ((label, value) in rows) echo("${label.padEnd(width)}  $value")
        if (steps.isEmpty()) return
        echo("")
        echo("Right folder, by the step that chose it:")
        for ((label, value) in steps) echo("${label.padEnd(width)}  $value")
    }
}
