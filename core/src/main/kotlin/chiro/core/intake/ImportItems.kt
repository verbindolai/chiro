package chiro.core.intake

import chiro.core.clients.ApiClient
import chiro.core.plan.PlanEngine
import chiro.core.plan.toJsonElement
import chiro.core.text.NoteText
import chiro.core.vault.FileNames
import chiro.core.vault.Flags
import chiro.core.vault.Location
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

/**
 * Turns the files of a source into the [ImportItem]s of a preview: the name each gets in the vault,
 * the head chiro writes for it, and what a reviewer should check. One for each preview, since it
 * keeps the names already taken. [given], [origin] and [zone] are the [Importer]'s.
 */
internal class ImportItems(
    private val given: Map<String, Importer.Given>,
    private val origin: String?,
    private val zone: ZoneId,
) {
    /** Whether an AI client sent the files: a Markdown document's head is then no author's own. */
    private val fromClient = origin?.startsWith(ApiClient.BY) == true

    /** The names taken in each folder, in lower case. */
    private val names = mutableMapOf<String, MutableSet<String>>()

    /** What chiro takes for true of a file, from the client, the file's own head, its name and its text. */
    private class Facts(
        val title: String,
        /** The document's date, else the day the file was last changed. */
        val date: LocalDate,
        val dateKnown: Boolean,
        val correspondent: String?,
        /** The file's own keys that the client gave a value of its own for. */
        val replaced: Set<String>,
        val flags: List<String>,
    )

    /** The item for [candidate] with its [suggestion]; [id] when it got one while planning. */
    fun item(
        candidate: ImportCandidate,
        suggestion: FilingSuggestion,
        id: String?,
    ): ImportItem {
        val known = given[candidate.relative]
        val ownDate =
            candidate.own
                ?.data
                ?.get("date")
                ?.let { runCatching { LocalDate.parse(it.toString()) }.getOrNull() }
        val facts = facts(candidate, suggestion, known, ownDate)
        val canonical = FileNames.canonical(facts.date, facts.correspondent, facts.title, candidate.extension)
        return ImportItem(
            candidate.relative,
            candidate.target,
            freeName(candidate.target, canonical),
            head(candidate, suggestion, facts),
            candidate.isNew,
            warnings(candidate, known, ownDate),
            suggestion,
            candidate.ocrNeed,
            candidate.ocr,
            candidate.ocrPages,
            candidate.ocrOff,
            candidate.file,
            id,
        )
    }

    private fun facts(
        candidate: ImportCandidate,
        suggestion: FilingSuggestion,
        known: Importer.Given?,
        ownDate: LocalDate?,
    ): Facts {
        val own = candidate.own
        val fromName = FromName.parse(candidate.name.substringBeforeLast('.'))
        val date = known?.fields?.date ?: ownDate ?: fromName.date ?: suggestion.date
        val replaced = replacedBy(known?.fields)
        val correspondent =
            own
                ?.data
                ?.get("correspondent")
                ?.takeIf { "correspondent" !in replaced }
                ?.toString()
                ?: suggestion.correspondent
        val title =
            known?.fields?.title ?: own
                ?.data
                ?.get("title")
                ?.toString()
                ?.ifBlank { null }
                ?: own?.let { firstHeading(it.body) }
                ?: fromName.titleWithout(correspondent).ifBlank { null }
                ?: suggestion.title
                ?: suggestion.type
                ?: candidate.name.substringBeforeLast('.')
        val modified = LocalDate.ofInstant(Files.getLastModifiedTime(candidate.file).toInstant(), zone)
        return Facts(
            title,
            date ?: modified,
            dateKnown = date != null,
            correspondent,
            replaced,
            Flags.union(candidate.flagged?.flags.orEmpty(), known?.flags.orEmpty()),
        )
    }

    /** A file's own keys that the client gave a value of its own for, in [fields]. */
    private fun replacedBy(fields: SuggestedFields?): Set<String> =
        buildSet {
            if (fields == null) return@buildSet
            fields.title?.let { add("title") }
            fields.type?.let { add("type") }
            fields.correspondent?.let { add("correspondent") }
            if (fields.tags.isNotEmpty()) add("tags")
        }

    /** [canonical], numbered as file names are when two source files end up with it in one [folder]. */
    private fun freeName(
        folder: String,
        canonical: String,
    ): String {
        val taken = names.getOrPut(folder) { mutableSetOf() }
        var name = canonical
        var n = 2
        while (name.lowercase() in taken) name = FileNames.numbered(canonical, n++)
        taken += name.lowercase()
        return name
    }

    /** What a reviewer should check of [candidate]; [ownDate] is the date its own head gives, if it reads as one. */
    private fun warnings(
        candidate: ImportCandidate,
        known: Importer.Given?,
        ownDate: LocalDate?,
    ): List<String> {
        val own = candidate.own
        val warnings = mutableListOf<String>()
        if (own != null) {
            if ("[[" in own.body) {
                warnings += "${candidate.relative} has [[links]]; imported files get new names, so check them"
            }
            own.data.keys.filter { keptByChiro(it) }.takeIf { it.isNotEmpty() }?.let {
                warnings += "${candidate.relative}: chiro's ${it.joinToString()} replace the note's own"
            }
            // A key is written as it is spelled: a client's may not bring a sign of its own.
            if (fromClient) {
                own.data.filterNot { plainKeys(it.toPair()) }.takeIf { it.isNotEmpty() }?.let {
                    warnings += "${candidate.relative}: ${it.size} of its keys are not plain words and stay out"
                }
            }
            if ("date" in own.data && ownDate == null) {
                warnings +=
                    "${candidate.relative}: its date \"${own.data["date"]}\" is not YYYY-MM-DD; chiro's replaces it"
            }
        }
        candidate.flagged?.let {
            warnings += "${candidate.relative}: ${it.describe()}; flags ${it.flags.joinToString()}"
        }
        known?.flags?.takeIf { it.isNotEmpty() }?.let {
            warnings += "${candidate.relative}: ${known.why ?: "its intake's check"}; flags ${it.joinToString()}"
        }
        return warnings
    }

    /** The frontmatter chiro writes for [candidate]: its notes file's, or the Markdown document's own. */
    private fun head(
        candidate: ImportCandidate,
        suggestion: FilingSuggestion,
        facts: Facts,
    ): Map<String, JsonElement> {
        val own = candidate.own
        return buildMap<String, JsonElement> {
            put("title", JsonPrimitive(facts.title))
            put("date", JsonPrimitive(facts.date.toString()))
            put("date_source", JsonPrimitive(if (facts.dateKnown) "document" else "received"))
            facts.correspondent?.let { put("correspondent", JsonPrimitive(it)) }
            (suggestion.type ?: own?.let { "note" })?.let { put("type", JsonPrimitive(it)) }
            if (suggestion.tags.isNotEmpty()) put("tags", JsonArray(suggestion.tags.map { JsonPrimitive(it) }))
            // A note's own keys win over chiro's guesses, not over what chiro keeps.
            own?.data?.forEach { (key, value) ->
                if (!keptByChiro(key) &&
                    key != "date" &&
                    key !in facts.replaced &&
                    (!fromClient || plainKeys(key to value))
                ) {
                    put(key, value.toJsonElement())
                }
            }
            put("imported_from", JsonPrimitive(candidate.relative))
            origin?.let { put("source", JsonPrimitive(it)) }
            putAll(Flags.metadata(facts.flags))
            if (Location.of(candidate.target).zone == Location.Zone.INBOX) {
                put("status", JsonPrimitive("inbox"))
                putAll(Inbox.toMetadata(suggestion))
            }
        }.let { head ->
            // The head chiro writes beside a file holds a stranger's words (the file's name,
            // a letterhead, what a classifier made of the text): none of them starts a
            // template command. A Markdown document is its author's own, head and all,
            // unless an AI client sent it: then its keys, and what chiro read from its
            // text, are a stranger's words too.
            if (own == null || fromClient) head.mapValues { NoteText.inert(it.value) } else head
        }
    }

    /**
     * The first `# Heading` of a note: in Markdown, the author's own title, as it reads. A
     * backslash before a sign is Markdown's, not the title's: `\#12` is `#12`.
     */
    private fun firstHeading(body: String): String? =
        body
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?.let { heading -> ESCAPED.replace(heading) { it.groupValues[1] } }
            ?.ifBlank { null }

    private companion object {
        /** A backslash before an ASCII sign, as Markdown escapes it. */
        val ESCAPED = Regex("""\\([!-/:-@\[-`{-~])""")

        /** A key as a note's head spells one: letters, digits, blanks, `_`, `-` and `.`. */
        val PLAIN_KEY = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_ .-]*""")

        /**
         * Whether [value] (a key and its value, a map or a list) has only [PLAIN_KEY]s, at any
         * depth: the frontmatter writer writes a key as it is spelled.
         */
        fun plainKeys(value: Any?): Boolean =
            when (value) {
                is Pair<*, *> -> PLAIN_KEY.matches(value.first.toString()) && plainKeys(value.second)
                is Map<*, *> -> value.entries.all { plainKeys(it.key to it.value) }
                is List<*> -> value.all { plainKeys(it) }
                else -> true
            }

        val KEPT =
            setOf(
                "status",
                "added",
                "filed",
                "source",
                "date_source",
                "imported_from",
                "pages",
                "ocr",
                "signed",
                "flags",
            )

        /**
         * Keys chiro writes itself; a note's own value for one of them does not come in (ownership). The inbox and
         * trash keys go by prefix, nested or flat.
         */
        fun keptByChiro(key: String) =
            key in PlanEngine.IDENTITY_KEYS ||
                key in KEPT ||
                key == "suggestion" ||
                key.startsWith("suggested_") ||
                key == "trashed" ||
                key.startsWith("trashed_")
    }
}
