package chiro.core.intake

import chiro.core.classify.ClassifierStep
import chiro.core.vault.Location

/** Measures the suggestions for a source on the files of [scan] whose folder is certain; see [Importer.evaluate]. */
internal class SuggestionMeasure(
    private val scan: SourceScan,
    private val suggestions: ImportSuggestions,
) {
    fun evaluate(): SuggestionEval {
        val known = scan.candidates.filter { it.certain }
        val readable = known.filter { it.text.length >= SuggestionEval.MIN_TEXT }
        val sizes = known.groupingBy { it.target }.eachCount()

        fun score(hinted: Boolean): SuggestionEval.Score {
            val score = SuggestionEval.Score()
            for (candidate in readable) {
                val s = suggestions.suggest(candidate, hinted = hinted, holdOut = true)
                score.add(candidate.relative, candidate.target, s, recurring = sizes.getValue(candidate.target) > 1)
            }
            return score
        }
        return SuggestionEval(
            known = known.size,
            withoutText = known.size - readable.size,
            hinted = score(hinted = true),
            blind = score(hinted = false),
            variants = variants(known),
            folders = Suggester.folders(scan.snapshot).filter { Location.of(it).zone == Location.Zone.VAULT }.sorted(),
            // Every known file, scans without text too: another classifier may need only the name.
            cases =
                known.map { c ->
                    SuggestionEval.Case(
                        c.relative,
                        c.name,
                        c.text,
                        c.target,
                        suggestions.suggest(c, hinted = false, holdOut = true),
                        suggestions.suggest(c, hinted = true, holdOut = true),
                    )
                },
        )
    }

    /**
     * Every file with a known folder, scans without text included: the chain alone, the chain
     * with the cloud classifier on its view, and, to measure what the view costs, the classifier
     * with every name. For the classifier the files are split in two halves; each half
     * is classified with only the other half's names as examples.
     */
    private fun variants(known: List<ImportCandidate>): List<SuggestionEval.Variant> {
        fun chain(hinted: Boolean) =
            known.associate {
                it.relative to
                    suggestions.suggest(it, hinted = hinted, holdOut = true)
            }
        val blind = chain(hinted = false)
        val hinted = chain(hinted = true)

        fun score(
            label: String,
            picks: Map<String, FilingSuggestion>,
            base: Map<String, FilingSuggestion>? = null,
        ): SuggestionEval.Variant {
            fun right(
                c: ImportCandidate,
                s: FilingSuggestion?,
            ) = s != null && !s.newFolder && s.folder == c.target
            val withText = known.filter { it.text.length >= SuggestionEval.MIN_TEXT }
            val changed =
                base
                    ?.let { b ->
                        known.filter { picks[it.relative]?.folder != b[it.relative]?.folder }
                    }.orEmpty()
            return SuggestionEval.Variant(
                label = label,
                files = known.size,
                right = known.count { right(it, picks[it.relative]) },
                withText = withText.size,
                withTextRight = withText.count { right(it, picks[it.relative]) },
                changed = changed.size,
                fixed = changed.count { right(it, picks[it.relative]) },
                broke = changed.count { right(it, base!![it.relative]) },
            )
        }
        val variants = mutableListOf(score("chain, text only", blind), score("chain, category known", hinted))
        val step = suggestions.step ?: return variants

        fun cloud(
            base: Map<String, FilingSuggestion>,
            withHint: Boolean,
            everyName: Boolean,
        ): Map<String, FilingSuggestion> {
            val sorted = known.sortedBy { it.relative }
            val halves =
                listOf(0, 1).map { half -> sorted.filterIndexed { i, _ -> i % 2 == half } }
            val picks = base.toMutableMap()
            for ((h, half) in halves.withIndex()) {
                val view = suggestions.view(step, halves[1 - h], everyName)
                val cases =
                    half.map {
                        val within =
                            if (withHint) {
                                it.target
                                    .split('/')
                                    .take(2)
                                    .joinToString("/")
                            } else {
                                null
                            }
                        ClassifierStep.Case(it.relative, it.name, it.text, base.getValue(it.relative), within)
                    }
                picks.putAll(step.review(view, cases, suggestions.suggester, everyName))
            }
            return picks
        }
        variants += score("chain + cloud view, text only", cloud(blind, withHint = false, everyName = false), blind)
        variants +=
            score("chain + cloud view, category known", cloud(hinted, withHint = true, everyName = false), hinted)
        variants +=
            score("chain + cloud, every name (comparison)", cloud(blind, withHint = false, everyName = true), blind)
        return variants
    }
}
