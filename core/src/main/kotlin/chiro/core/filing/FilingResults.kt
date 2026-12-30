package chiro.core.filing

import chiro.core.journal.FilingRecord
import chiro.core.journal.SourceResult
import chiro.core.journal.Tally
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.SortedMap

/**
 * What the records of the owner's filings add up to. A document filed again after an undo counts once,
 * with its last record. One that chiro noted no suggestion for, because it was in the inbox before
 * chiro did, is only counted as [unknown].
 */
class FilingResults(
    records: List<FilingRecord>,
    /** The first month that counts; null for all of them. */
    since: YearMonth? = null,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** How chiro's suggestion for one document did. */
    enum class Outcome { RIGHT, CHANGED, NONE }

    data class Month(
        val filed: Int = 0,
        val right: Int = 0,
        val changed: Int = 0,
        val none: Int = 0,
    )

    /** How one source did, field by field. */
    data class Source(
        val folder: Tally = Tally(),
        val category: Tally = Tally(),
        val type: Tally = Tally(),
        val correspondent: Tally = Tally(),
        val title: Tally = Tally(),
        val date: Tally = Tally(),
        val tags: Tally = Tally(),
    ) {
        val isEmpty: Boolean get() = listOf(folder, category, type, correspondent, title, date, tags).all { it.of == 0 }

        operator fun plus(r: SourceResult) =
            Source(
                folder + r.folderRight,
                category + r.categoryRight,
                type + r.typeRight,
                correspondent + r.correspondentRight,
                title + r.titleRight,
                date + r.dateRight,
                tags + r.tagsRight,
            )
    }

    private val last: List<Pair<YearMonth, FilingRecord>> =
        records
            .associateBy { it.doc }
            .values
            .mapNotNull { r -> month(r)?.let { it to r } }
            .filter { (month, _) -> since == null || month >= since }

    private val known = last.filter { (_, r) -> sources(r).isNotEmpty() }

    val unknown: Int = last.size - known.size

    /** Newest first, without the months nothing was filed in. */
    val months: Map<YearMonth, Month> =
        known.groupBy({ it.first }, { it.second }).toSortedMap(reverseOrder()).mapValues { (_, of) ->
            val outcomes = of.groupingBy { outcome(it) }.eachCount()
            Month(
                of.size,
                outcomes[Outcome.RIGHT] ?: 0,
                outcomes[Outcome.CHANGED] ?: 0,
                outcomes[Outcome.NONE] ?: 0,
            )
        }

    val total: Month =
        months.values.fold(Month()) { a, b ->
            Month(a.filed + b.filed, a.right + b.right, a.changed + b.changed, a.none + b.none)
        }

    /** By [SOURCES], in that order, without those that suggested nothing. */
    val sources: Map<String, Source> =
        SOURCES
            .associateWith { name ->
                known.mapNotNull { (_, r) -> sources(r)[name] }.fold(Source(), Source::plus)
            }.filterValues { !it.isEmpty }

    /** The numbers of two folders, the suggested and the one the owner chose instead, and how often. */
    val corrected: List<Pair<Pair<String, String>, Int>> =
        known
            .mapNotNull { (_, r) ->
                val deciding = deciding(r)?.takeIf { it.folderRight == false && it.newFolder != true }
                val from = deciding?.folder
                val to = r.folder
                if (from == null || to == null) null else from to to
            }.groupingBy { it }
            .eachCount()
            .toList()
            .sortedWith(compareByDescending<Pair<Pair<String, String>, Int>> { it.second }.thenBy { it.first.first })

    /** The right folders of [source] by what [key] says of each of its results, such as the step that chose it. */
    fun by(
        source: String,
        key: (FilingRecord, SourceResult) -> String?,
    ): SortedMap<String, Tally> {
        val tallies = sortedMapOf<String, Tally>()
        for ((_, r) in known) {
            val result = sources(r)[source] ?: continue
            if (result.folderRight == null) continue
            key(r, result)?.let { tallies[it] = (tallies[it] ?: Tally()) + result.folderRight }
        }
        return tallies
    }

    private fun month(r: FilingRecord): YearMonth? =
        runCatching { YearMonth.from(Instant.parse(r.ts).atZone(zone)) }.getOrNull()

    companion object {
        const val BUILTIN = "builtin"
        const val CLASSIFIER = "classifier"

        /** The owner's filing rules, all of them together. */
        const val RULE = "rule"

        /** In the order they get to see a document. */
        val SOURCES = listOf(RULE, BUILTIN, CLASSIFIER)

        private fun sources(r: FilingRecord): Map<String, SourceResult> =
            buildMap {
                r.builtin?.let { put(BUILTIN, it) }
                r.classifier?.let { put(CLASSIFIER, it) }
                r.rule?.let { put(RULE, it) }
            }

        /**
         * The source whose folder the inbox showed. A rule's stays whatever the others say; one that
         * filled in other fields only leaves the folder to them. The classifier's takes the place of chiro's own, also
         * where it answered a sealed area in which chiro found none.
         */
        private fun deciding(r: FilingRecord): SourceResult? =
            r.rule?.takeIf { it.folder != null }
                ?: r.classifier?.takeIf { it.folder != null || it.within != null }
                ?: r.builtin

        fun outcome(r: FilingRecord): Outcome =
            when (deciding(r)?.folderRight) {
                true -> Outcome.RIGHT
                false -> Outcome.CHANGED
                null -> Outcome.NONE
            }
    }
}
