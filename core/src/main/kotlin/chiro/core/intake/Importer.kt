package chiro.core.intake

import chiro.core.classify.CloudClassifier
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrResult
import chiro.core.plan.CreateFolder
import chiro.core.plan.ImportFile
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import java.nio.file.Path
import java.time.ZoneId

/**
 * Brings an existing Johnny.Decimal folder into the vault (`chiro import`). The source is only
 * read: files are copied. Each file keeps its place: the folder the mapping names, else the vault
 * ID with the same number, else the inbox, where it gets a suggestion like any new arrival. Its
 * name becomes the canonical one, from the date and title in the old name or, failing that, in the
 * text. A Markdown file comes in as a Markdown document: chiro writes its frontmatter into the
 * copy and keeps the note's own keys, except those chiro keeps itself.
 * Canvases, empty notes, code and mapped-out folders are skipped, each with its reason. One plan
 * per category, for review like any other.
 */
class Importer(
    private val service: VaultService,
    private val source: Path,
    private val mapping: ImportMapping = ImportMapping(),
    /** The day a file was last changed, where no name or text gives its date: in the vault's zone. */
    private val zone: ZoneId = service.zone,
    /** The opt-in cloud classifier; null keeps every suggestion local. */
    private val classifier: CloudClassifier? = null,
    /**
     * OCR for a source scan without text, or an image: run while planning,
     * so the suggestion reads the text, and put in place by the import's plan. Null imports such
     * files as they are; `chiro ocr` can add their text later.
     */
    private val ocr: ((Path, OcrCheck.Need) -> OcrResult?)? = null,
    /** Who imports, in plans and the journal: you, or chiro itself for a mirror's inbox. */
    private val by: String = "user",
    /** The notes files' `source`, when it is not `import`: `mirror:<name>`, `client:<id>`. */
    private val origin: String? = null,
    /**
     * What the caller knows of a source file beyond its bytes, by its path relative to the source:
     * the flags the caller's own checks of it call for, such as those of a client's text before
     * chiro escaped it.
     */
    private val given: Map<String, Given> = emptyMap(),
    /** The files get an id while planning, for the caller to have them reviewed after the import ([ReviewWorker]). */
    private val named: Boolean = false,
) {
    /** What a caller knows of a file it hands over, beside the file itself. */
    data class Given(
        /** Flags the caller's checks call for, added to the file's own. */
        val flags: List<String> = emptyList(),
        /** What the caller found, for the plan's reviewer: "the client's text reads like an attack on a model". */
        val why: String? = null,
        /** The fields an AI client gave with the file: suggested before chiro's own. */
        val fields: SuggestedFields? = null,
    )

    fun preview(): ImportPreview {
        val scan = scan()
        val ids = mutableMapOf<String, String>()
        if (named) scan.candidates.forEach { ids[it.relative] = Ulid.next() }
        val kept = mutableMapOf<String, KeptSuggestion>()
        val suggestions = ImportSuggestions(service, scan, classifier).all(given, origin, ids, kept)
        val items = ImportItems(given, origin, zone)
        return ImportPreview(
            scan.candidates.map { items.item(it, suggestions.getValue(it.relative), ids[it.relative]) },
            scan.skipped,
            kept,
        )
    }

    /** The first pass: every source file with its target, if certain, and its text; or why it stays out. */
    private fun scan(): SourceScan = SourceScanner(service, source, mapping, ocr).scan()

    /**
     * Measures the suggestions on the files whose folder is certain (by ID number or mapping):
     * each is held out as if it came in without a place, the suggester learns from the others,
     * and its suggestion is checked against where the file really goes. Twice: knowing the
     * file's category from its source folder, as for a file lying loose in a category, and
     * knowing nothing, as for a file outside the Johnny.Decimal tree. Reads only.
     */
    fun evaluate(): SuggestionEval {
        val scan = scan()
        return SuggestionMeasure(scan, ImportSuggestions(service, scan, classifier)).evaluate()
    }

    /** Stores one plan per category (the inbox is one more), each creating its new IDs first. */
    fun propose(preview: ImportPreview = preview()): List<Plan> {
        // All or nothing: when one category's plan is refused, the ones proposed before it go too.
        val proposed = mutableListOf<Plan>()
        try {
            proposeEach(preview) { proposed += it }
        } catch (e: Exception) {
            proposed.forEach { runCatching { service.reject(it.id) } }
            throw e
        }
        return proposed
    }

    private fun proposeEach(
        preview: ImportPreview,
        each: (Plan) -> Unit,
    ) {
        preview.items
            .groupBy {
                if (it.toInbox) {
                    "inbox"
                } else {
                    it.folder
                        .split('/')
                        .take(2)
                        .joinToString("/")
                }
            }.toSortedMap()
            .map { (_, items) ->
                val ops = mutableListOf<Op>()
                val kept = mutableMapOf<String, KeptSuggestion>()
                items
                    .filter { it.newFolder }
                    .map { it.folder }
                    .distinct()
                    // New IDs inherit their category's tier.
                    .forEach { ops += CreateFolder(it, tier = null) }
                items.forEach {
                    // A file with its OCR done gets its id now, so the OCR operation can name it, and
                    // so does one for the inbox, whose suggestion is kept under it.
                    val own = preview.kept[it.relative]
                    val id = it.id ?: (it.ocr ?: own)?.let { Ulid.next() }
                    if (id != null && own != null) kept[id] = own
                    ops +=
                        ImportFile(
                            (it.file ?: source.resolve(it.relative)).toAbsolutePath().toString(),
                            it.folder,
                            it.name,
                            it.set,
                            id,
                        )
                    if (id != null && it.ocr != null) ops += it.ocr.op(id)
                }
                each(service.propose(ops, by = by, risks = items.flatMap { it.warnings }))
                kept.forEach { (id, own) -> service.suggestions.put(id, own) }
            }
    }
}
