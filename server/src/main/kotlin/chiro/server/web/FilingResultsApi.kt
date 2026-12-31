package chiro.server.web

import chiro.core.BuildInfo
import chiro.core.filing.FilingResults
import chiro.core.filing.FilingRules
import chiro.core.intake.Suggester
import chiro.core.journal.FilingRecord
import chiro.core.journal.SourceResult
import chiro.core.journal.Tally
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

@Serializable
data class SourceView(
    /** `builtin` for chiro's own logic, `classifier`, or `rule` for the owner's filing rules. */
    val source: String,
    val folder: Tally,
    val category: Tally,
    val type: Tally,
    val correspondent: Tally,
    val title: Tally,
    val date: Tally,
    val tags: Tally,
)

@Serializable
data class MonthView(
    /** As `2026-12`. */
    val month: String,
    val filed: Int,
    val right: Int,
    val changed: Int,
    val none: Int,
)

@Serializable
data class CorrectedView(
    /** The suggested folder's number, and its path if the vault still has it. */
    val number: String,
    val from: String? = null,
    /** The folder the owner filed into instead. */
    val to: String,
    val times: Int,
)

@Serializable
data class FilingResultsAnswer(
    /** Something is recorded, in the period or outside it. */
    val recorded: Boolean,
    val filed: Int,
    val right: Int,
    val changed: Int,
    val none: Int,
    /** Filed too, but in the inbox before chiro noted its suggestions. */
    val unknown: Int,
    val sources: List<SourceView>,
    val months: List<MonthView>,
    val corrected: List<CorrectedView>,
)

/** What "Save numbers" writes: totals without a document, a folder or a word of one. */
@Serializable
data class FilingNumbers(
    /** Says what this is, to whoever opens the file. */
    val about: String = "How good chiro's filing suggestions were: totals only, no documents and no folders.",
    val chiro: String,
    val made: String,
    val filed: Int,
    val right: Int,
    val changed: Int,
    val none: Int,
    val months: List<MonthView>,
    val sources: List<SourceView>,
    /** Right folders of each source, by what may explain them. */
    val by: Map<String, Map<String, Map<String, Tally>>>,
)

/** How good the filing suggestions were. For the owner alone. */
internal fun Route.filingResultRoutes(context: OwnerContext) {
    get("/filing/results") {
        val months =
            call.request.queryParameters["months"]
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        call.respond(withContext(Dispatchers.IO) { answer(context, months) })
    }
    get("/filing/results/numbers") {
        call.respond(withContext(Dispatchers.IO) { numbers(context) })
    }
    delete("/filing/results") {
        withContext(Dispatchers.IO) { context.vault.deleteResults() }
        call.respond(HttpStatusCode.NoContent)
    }
}

/** From this often on, a correction is one that happens again. */
private const val REPEATED = 2

private const val CORRECTIONS = 5

private fun answer(
    context: OwnerContext,
    months: Int?,
): FilingResultsAnswer {
    val folders = Suggester.folders(context.snapshot())
    val records =
        context.vault
            .results()
            ?.read()
            .orEmpty()
    val results = FilingResults(records, months?.let { YearMonth.now().minusMonths(it - 1L) })
    return FilingResultsAnswer(
        recorded = records.isNotEmpty(),
        filed = results.total.filed,
        right = results.total.right,
        changed = results.total.changed,
        none = results.total.none,
        unknown = results.unknown,
        sources = sources(results),
        months = months(results),
        corrected =
            results.corrected
                .filter { it.second >= REPEATED }
                .mapNotNull { (folder, times) ->
                    val (from, to) = folder
                    // One that is gone cannot be named, and no rule can lead there.
                    FilingRules.folderOf(to, folders)?.let {
                        CorrectedView(from, FilingRules.folderOf(from, folders), it, times)
                    }
                }.take(CORRECTIONS),
    )
}

private fun numbers(context: OwnerContext): FilingNumbers {
    val results =
        FilingResults(
            context.vault
                .results()
                ?.read()
                .orEmpty(),
        )
    val keys: Map<String, (FilingRecord, SourceResult) -> String?> =
        mapOf(
            "logic" to { _, s -> s.logic },
            "model" to { _, s -> s.model },
            // To one place after the point: how sure chiro was.
            "similarity" to { _, s -> s.similarity?.let { "%.1f".format(Locale.ROOT, it) } },
            "text" to { r, _ -> r.text?.let { if (it) "read" else "name only" } },
            "added" to { r, _ -> r.source },
            "folder_existed" to { r, _ -> if (r.existed) "yes" else "no" },
            "version" to { r, _ -> r.version },
        )
    return FilingNumbers(
        chiro = BuildInfo.version,
        made = LocalDate.now().toString(),
        filed = results.total.filed,
        right = results.total.right,
        changed = results.total.changed,
        none = results.total.none,
        months = months(results),
        sources = sources(results),
        by =
            results.sources.keys.associateWith { source ->
                keys.mapValues { (_, key) -> results.by(source, key) }.filterValues { it.isNotEmpty() }
            },
    )
}

private fun months(results: FilingResults): List<MonthView> =
    results.months.map { (month, m) -> MonthView(month.toString(), m.filed, m.right, m.changed, m.none) }

private fun sources(results: FilingResults): List<SourceView> =
    results.sources.map { (name, s) ->
        SourceView(name, s.folder, s.category, s.type, s.correspondent, s.title, s.date, s.tags)
    }
