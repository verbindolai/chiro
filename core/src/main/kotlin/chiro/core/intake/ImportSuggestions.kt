package chiro.core.intake

import chiro.core.classify.ClassifierStep
import chiro.core.classify.CloudClassifier
import chiro.core.filing.FilingRules
import chiro.core.filing.Looks
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Location
import java.time.Instant

/**
 * The second pass over a source: what chiro suggests for each file of [scan], by its own suggester
 * and, when there is a [classifier], by the cloud step after it.
 */
internal class ImportSuggestions(
    private val service: VaultService,
    private val scan: SourceScan,
    private val classifier: CloudClassifier?,
) {
    /**
     * Learns from the vault's filed documents and from the files this import puts in their place for
     * certain (by ID number or mapping), with the text and name they come with; the files going to
     * the inbox only tell it which words are rare. Right after `chiro init --from` the vault holds no
     * documents, and the certain files are all there is to learn from. The vault's examples are the
     * service's, kept between imports: an upload reads no filed document.
     */
    val suggester: Suggester =
        scan.candidates.filter { it.certain && it.text.isNotBlank() }.let { known ->
            Suggester(
                folders = Suggester.folders(scan.snapshot) + known.map { it.target },
                examples = service.examples.of(scan.snapshot) + known.map { it.example() },
                unlabeled = scan.candidates.filter { !it.certain }.map { it.text },
            )
        }

    /** The cloud step, when a classifier is on; it reads the vault's tiers from policies.yaml. */
    val step: ClassifierStep? =
        classifier?.let { ClassifierStep(it, Policies.of(scan.snapshot), scan.snapshot.folderNotes) }

    /**
     * The suggestion for every file, by its path in the source. [ids] gets the id of each file the
     * classifier's audit record names; [given] is as the [Importer]'s, sent by [origin].
     */
    fun all(
        given: Map<String, Importer.Given>,
        origin: String?,
        ids: MutableMap<String, String>,
        /** Gets each source's own suggestion for the files going to the inbox. */
        kept: MutableMap<String, KeptSuggestion> = mutableMapOf(),
    ): Map<String, FilingSuggestion> {
        val rules = FilingRules.of(scan.snapshot)
        val known = Suggester.folders(scan.snapshot)
        val local = mutableSetOf<String>()
        val suggestions =
            scan.candidates
                .associate { c ->
                    val own = suggest(c)
                    if (Location.of(c.target).zone != Location.Zone.INBOX) return@associate c.relative to own
                    // Before the owner's rules: a rule's pick is not chiro's own.
                    kept[c.relative] = KeptSuggestion.of(own, Instant.now())
                    val ruled = rules.apply(own, Looks(c.name, c.text, origin), known)
                    if (ruled.staysLocal) local += c.relative
                    c.relative to ruled.suggestion
                }.toMutableMap()
        step?.let { step ->
            // Files a rule placed for certain, by number, mapping or a named folder, stay with it.
            val cases =
                scan.candidates
                    .filter { !it.certain && it.group == null }
                    .map {
                        ClassifierStep.Case(
                            it.relative,
                            it.name,
                            it.text,
                            suggestions.getValue(it.relative),
                            it.hint,
                            doc = ids.getOrPut(it.relative) { Ulid.next() },
                            client = given[it.relative]?.fields,
                            local = it.relative in local,
                        )
                    }
            val view = view(step, scan.candidates.filter { it.certain })
            val changed =
                step.review(view, cases, suggester, answered = { key, said ->
                    kept.computeIfPresent(key) { _, k -> k.copy(classifier = said) }
                })
            suggestions.putAll(changed)
        }
        val policies = Policies.of(scan.snapshot)
        for ((relative, known) in given) {
            suggestions.computeIfPresent(relative) { _, s -> s.givenBy(known.fields, origin, policies) }
        }
        return suggestions
    }

    /** What the classifier sees of the vault, with the files [placed] by this import as if they were in it. */
    fun view(
        step: ClassifierStep,
        placed: List<ImportCandidate>,
        everyName: Boolean = false,
    ) = step.view(folders(), examples(step, placed, everyName), everyName, scan.snapshot.documents)

    private fun folders(): Set<String> =
        Suggester.folders(scan.snapshot) + scan.candidates.filter { it.certain }.map { it.target }

    /**
     * File names to show under each ID folder: the vault's filed documents and the [placed] files
     * of this import, except those whose own tier denies cloud clients (a rule may seal a type).
     */
    private fun examples(
        step: ClassifierStep,
        placed: List<ImportCandidate>,
        everyName: Boolean,
    ): Map<String, List<String>> {
        val policies = Policies.of(scan.snapshot)
        val resolver = policies?.let { TierResolver(it, scan.snapshot.folderNotes) }
        val examples = mutableMapOf<String, MutableList<String>>()
        for (document in scan.snapshot.documents) {
            if (document.location.zone != Location.Zone.VAULT || document.location.id == null) continue
            val tier = resolver?.resolve(document)?.effective
            if (!everyName && tier != null && policies.deniesCloud(tier)) continue
            examples.getOrPut(document.location.folder) { mutableListOf() } += document.fileName
        }
        for (candidate in placed) {
            if (!everyName && step.sealed(candidate.target)) continue
            examples.getOrPut(candidate.target) { mutableListOf() } += candidate.name
        }
        return examples
    }

    /**
     * The suggestion for one candidate. A file going to the inbox is suggested within the vault
     * category its source folder has the number of, if any. [holdOut] suggests a file whose folder
     * is known as if it were not: with its category as the hint when [hinted], else blind.
     */
    fun suggest(
        candidate: ImportCandidate,
        hinted: Boolean = true,
        holdOut: Boolean = false,
    ): FilingSuggestion {
        val within =
            when {
                holdOut ->
                    if (hinted) {
                        candidate.target
                            .split('/')
                            .take(2)
                            .joinToString("/")
                    } else {
                        null
                    }
                candidate.certain -> null
                else -> candidate.hint
            }
        // A file whose folder is known is one of the examples: it must not be its own neighbour.
        val exclude = if (candidate.certain) candidate.exampleId else null
        val suggestion = suggester.suggest(candidate.text, candidate.name, within, exclude)
        // A folder you named yourself ("61 Versicherung/Lindwurm") says more than any text: its
        // files go to the ID of that name, existing or new, all of them to the same one.
        if (holdOut || candidate.group == null || within == null) return suggestion
        val existing = suggester.idNamed(within, candidate.group)
        val folder = existing ?: suggester.newId(within, candidate.group) ?: return suggestion
        return suggestion.copy(folder = folder, newFolder = existing == null, logic = Logic.SOURCE_FOLDER)
    }
}
