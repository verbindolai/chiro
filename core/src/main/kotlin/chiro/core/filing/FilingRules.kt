package chiro.core.filing

import chiro.core.intake.FilingSuggestion
import chiro.core.intake.SuggestedFields
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.common.ScalarStyle
import java.text.Normalizer
import java.util.Locale
import kotlin.io.path.readText

/** Where a [Condition] looks. */
enum class Where(
    val wire: String,
) {
    /** The file's name and the letterhead: the first lines of the text. */
    HEAD("head"),

    /** The file's name and the whole text. */
    TEXT("text"),

    /** Who added the document: `you`, `client:<id>` or `mirror:<name>`. */
    ADDED_BY("added_by"),
}

/** Any one of [any] is enough. */
data class Condition(
    val where: Where,
    val any: List<String>,
)

/** One of the owner's rules: what a new document looks like, and what is then filled in. */
data class FilingRule(
    val name: String,
    /** All of them must fit. */
    val conditions: List<Condition>,
    /** None of them may fit. */
    val exceptions: List<Condition> = emptyList(),
    /** An ID folder's number, such as `41.02`: a renamed folder is still the same. */
    val folder: String? = null,
    val type: String? = null,
    val correspondent: String? = null,
    /** `{year}` in a tag is the year of the document's date. */
    val tags: List<String> = emptyList(),
    /** Tells rules apart whatever their names; chiro gives one to a rule made in the web app. */
    val id: String? = null,
)

/** What a rule may look at of a document. */
class Looks(
    val fileName: String,
    source: String?,
    text: () -> String,
) {
    constructor(fileName: String, text: String, source: String?) : this(fileName, source, { text })

    private val whole by lazy { FilingRules.normal("$fileName\n${text()}") }
    private val head by lazy { FilingRules.normal("$fileName\n${FilingRules.letterhead(text())}") }
    private val addedBy = source?.takeIf { it.startsWith("client:") || it.startsWith("mirror:") } ?: FilingRules.YOU

    internal fun fits(condition: Condition): Boolean =
        when (condition.where) {
            Where.HEAD -> condition.any.any { FilingRules.contains(head, it) }
            Where.TEXT -> condition.any.any { FilingRules.contains(whole, it) }
            Where.ADDED_BY -> addedBy in condition.any
        }
}

/**
 * The owner's filing rules, `00-09 System/01 Chiro/filing.yaml`. They run on the server, before
 * anything goes to the cloud classifier, and only fill in suggestions: the owner still files. Only
 * the owner's tools write the file; no AI client, mirror or model gets anything of it.
 */
class FilingRules(
    val rules: List<FilingRule>,
    /** Why the file cannot be used; then no rule applies, and no document goes to the classifier. */
    val broken: String? = null,
) {
    /** [suggestion] with what the rules fill in; [staysLocal] keeps the document from the classifier. */
    data class Ruled(
        val suggestion: FilingSuggestion,
        val staysLocal: Boolean,
    )

    /**
     * [s] with what the rules say of a document that [looks] like this: for each field the first rule
     * that fills it in, and the tags of every rule that fits. [folders] are the vault's. A rule whose
     * folder is gone leaves the folder open, and the document stays on the server: the folder may
     * have been a sealed one.
     */
    fun apply(
        s: FilingSuggestion,
        looks: Looks,
        folders: Collection<String>,
    ): Ruled {
        if (broken != null) return Ruled(s, staysLocal = true)
        val fitting = rules.filter { it.fits(looks) }
        if (fitting.isEmpty()) return Ruled(s, staysLocal = false)
        val folderRule = fitting.firstOrNull { it.folder != null }
        val folder = folderRule?.folder?.let { folderOf(it, folders) }
        val typeRule = fitting.firstOrNull { it.type != null }
        val senderRule = fitting.firstOrNull { it.correspondent != null }
        val tagged =
            fitting
                .associateWith { rule ->
                    rule.tags.mapNotNull { dated(it, s) }
                }.filterValues { it.isNotEmpty() }
        val type = typeRule?.type ?: s.type
        val correspondent = senderRule?.correspondent ?: s.correspondent
        val byRule =
            buildMap {
                if (folder != null) put(FOLDER, folderRule.name)
                typeRule?.let { put(TYPE, it.name) }
                senderRule?.let { put(CORRESPONDENT, it.name) }
                if (tagged.isNotEmpty()) put(TAGS, tagged.keys.joinToString(", ") { it.name })
            }
        return Ruled(
            s.copy(
                folder = folder ?: s.folder,
                newFolder = folder == null && s.newFolder,
                by = s.by.takeIf { folder == null },
                type = type,
                correspondent = correspondent,
                tags = (tagged.values.flatten() + s.tags).distinct(),
                rules =
                    SuggestedFields(
                        type = (s.rules?.type ?: s.type).takeIf { it != type },
                        title = s.rules?.title,
                        correspondent = (s.rules?.correspondent ?: s.correspondent).takeIf { it != correspondent },
                        folder = (s.rules?.folder ?: s.folder).takeIf { it != (folder ?: s.folder) },
                    ).takeUnless { it.isEmpty },
                byRule = byRule,
            ),
            staysLocal = folderRule != null && folder == null,
        )
    }

    /** The rules whose folder the vault does not have, with their place in the list from 1. */
    fun withoutFolder(folders: Collection<String>): List<Pair<Int, FilingRule>> =
        rules
            .mapIndexed { i, rule -> i + 1 to rule }
            .filter { (_, rule) -> rule.folder != null && folderOf(rule.folder, folders) == null }

    companion object {
        const val FILE = "filing.yaml"

        /** Who added a document that no client or mirror brought. */
        const val YOU = "you"

        const val FOLDER = "path"
        const val TYPE = "type"
        const val CORRESPONDENT = "correspondent"
        const val TAGS = "tags"

        /** The fields a rule can fill in, as the notes file's `suggested_by_rule_*` keys name them. */
        val FIELDS = listOf(FOLDER, TYPE, CORRESPONDENT, TAGS)

        const val MAX_RULES = 200
        private const val MAX_WORDS = 50
        private const val MAX_LENGTH = 200

        /** How much of a text is its letterhead: the first lines that hold something, up to so many characters. */
        private const val HEAD_LINES = 10
        private const val HEAD_CHARS = 500
        private const val YEAR = "{year}"

        private val NUMBER = Regex("""\d{2}\.\d{2}""")
        private val SLUG = Regex("""[a-z0-9][a-z0-9-]*""")
        private val BLANKS = Regex("""[\s\u00a0\u2007\u202f]+""")
        private val NONE = FilingRules(emptyList())

        /** The vault's rules; none without the file, and [broken] ones where it cannot be used. */
        fun of(snapshot: VaultSnapshot): FilingRules {
            val file = path(snapshot)?.let { snapshot.root.resolve(it) } ?: return NONE
            return try {
                parse(file.readText())
            } catch (e: Exception) {
                FilingRules(emptyList(), broken = e.message?.lineSequence()?.first() ?: "it cannot be read")
            }
        }

        /** The vault-relative path of the file; null without one. */
        fun path(snapshot: VaultSnapshot): String? =
            snapshot.systemFiles.firstOrNull { it.count { c -> c == '/' } == 2 && it.endsWith("/$FILE") }

        fun parse(yaml: String): FilingRules {
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<*, *>
                    ?: throw IllegalArgumentException("filing.yaml is not a YAML map")
            val listed = root["rules"] ?: return NONE
            require(listed is List<*>) { "rules in filing.yaml is not a list" }
            require(listed.size <= MAX_RULES) { "filing.yaml has more than $MAX_RULES rules" }
            return FilingRules(
                listed.mapIndexed { i, entry ->
                    require(entry is Map<*, *>) { "rule ${i + 1} is not a map" }
                    val fill = entry["set"] as? Map<*, *> ?: emptyMap<Any, Any>()
                    val rule =
                        FilingRule(
                            name = entry["name"]?.toString().orEmpty(),
                            conditions = conditions(entry["when"], i),
                            exceptions = conditions(entry["unless"], i),
                            folder = fill["folder"]?.let { number(it) },
                            type = fill["type"]?.toString(),
                            correspondent = fill["correspondent"]?.toString(),
                            tags = strings(fill["tags"]),
                            id = entry["id"]?.toString(),
                        )
                    problem(rule)?.let { throw IllegalArgumentException("rule ${i + 1}: $it") }
                    rule
                },
            )
        }

        /** What is wrong with [rule], in a sentence for the owner; null when it can be used. */
        fun problem(rule: FilingRule): String? {
            val conditions = rule.conditions + rule.exceptions
            val texts = listOfNotNull(rule.name, rule.correspondent) + rule.tags + conditions.flatMap { it.any }
            return when {
                rule.name.isBlank() -> "A rule needs a name."
                rule.conditions.isEmpty() -> "A rule needs a condition."
                conditions.any { it.any.isEmpty() || it.any.size > MAX_WORDS } ->
                    "A condition needs 1 to $MAX_WORDS words."
                conditions.any { c -> c.any.any { !usable(c.where, it) } } ->
                    "A condition's word needs a letter or a digit."
                rule.folder == null && rule.type == null && rule.correspondent == null && rule.tags.isEmpty() ->
                    "A rule needs something to fill in."
                rule.folder != null && !NUMBER.matches(rule.folder) ->
                    "A rule's folder is an ID folder's number, such as 41.02."
                rule.type != null && !SLUG.matches(rule.type) ->
                    "A type has small letters, digits and hyphens only."
                rule.correspondent != null && rule.correspondent.isBlank() -> "The correspondent is empty."
                rule.tags.any { it.isBlank() } -> "A tag is empty."
                texts.any { it.length > MAX_LENGTH || it.any(Char::isISOControl) } ->
                    "A name or word is longer than $MAX_LENGTH characters or holds a line break."
                else -> null
            }
        }

        private fun usable(
            where: Where,
            word: String,
        ) = if (where == Where.ADDED_BY) word.isNotBlank() else word.any(Char::isLetterOrDigit)

        /** [rules] as the file has them. */
        fun write(rules: List<FilingRule>): String {
            val settings =
                DumpSettings
                    .builder()
                    .setDefaultFlowStyle(FlowStyle.BLOCK)
                    .setDefaultScalarStyle(ScalarStyle.PLAIN)
                    .setWidth(1000)
                    .build()

            fun conditions(of: List<Condition>) = of.map { mapOf("in" to it.where.wire, "any" to it.any) }
            val root =
                mapOf(
                    "chiro" to 0,
                    "rules" to
                        rules.map { rule ->
                            buildMap<String, Any> {
                                rule.id?.let { put("id", it) }
                                put("name", rule.name)
                                put("when", conditions(rule.conditions))
                                if (rule.exceptions.isNotEmpty()) put("unless", conditions(rule.exceptions))
                                put(
                                    "set",
                                    buildMap<String, Any> {
                                        rule.folder?.let { put("folder", it) }
                                        rule.type?.let { put("type", it) }
                                        rule.correspondent?.let { put("correspondent", it) }
                                        if (rule.tags.isNotEmpty()) put("tags", rule.tags)
                                    },
                                )
                            }
                        },
                )
            return HEADER + Dump(settings).dumpToString(root)
        }

        private const val HEADER =
            "# Your filing rules: what chiro fills in for new documents, checked from top to bottom.\n" +
                "# The web app (Inbox > Filing rules) writes this file anew when you change a rule there.\n"

        private fun conditions(
            value: Any?,
            rule: Int,
        ): List<Condition> {
            if (value == null) return emptyList()
            require(value is List<*>) { "rule ${rule + 1}: its conditions are not a list" }
            return value.map { entry ->
                require(entry is Map<*, *>) { "rule ${rule + 1}: a condition is not a map" }
                val where =
                    Where.entries.firstOrNull { it.wire == entry["in"]?.toString() }
                        ?: throw IllegalArgumentException(
                            "rule ${rule + 1}: a condition looks in ${Where.entries.joinToString(" or ") { it.wire }}",
                        )
                Condition(where, strings(entry["any"]))
            }
        }

        private fun strings(value: Any?): List<String> =
            when (value) {
                null -> emptyList()
                is List<*> -> value.map { it?.toString().orEmpty() }
                else -> listOf(value.toString())
            }

        /** YAML reads an unquoted 41.10 as the number 41.1. */
        private fun number(value: Any): String =
            if (value is Double) "%05.2f".format(Locale.ROOT, value) else value.toString()

        /** The ID folder in [folders] with [number]. */
        fun folderOf(
            number: String,
            folders: Collection<String>,
        ): String? =
            folders.firstNotNullOfOrNull { path ->
                val place = Location.of(path)
                path.takeIf { place.zone == Location.Zone.VAULT && place.number == number }
            }

        private fun dated(
            tag: String,
            s: FilingSuggestion,
        ): String? = if (YEAR in tag) s.date?.let { tag.replace(YEAR, it.year.toString()) } else tag

        /** The first lines of [text] that hold something; a heading chiro put above OCR text is none of them. */
        internal fun letterhead(text: String): String =
            text
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .take(HEAD_LINES)
                .joinToString("\n")
                .take(HEAD_CHARS)

        /** One spelling for an umlaut, one blank for any space, no capitals. */
        internal fun normal(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFC).replace(BLANKS, " ").lowercase(Locale.ROOT)

        /** Whether [text], already [normal], has [word] as a word or words of its own. */
        internal fun contains(
            text: String,
            word: String,
        ): Boolean {
            val wanted = normal(word).trim()
            if (wanted.isEmpty()) return false
            var at = text.indexOf(wanted)
            while (at >= 0) {
                val before = text.getOrNull(at - 1)
                val after = text.getOrNull(at + wanted.length)
                val starts = before == null || !before.isLetterOrDigit() || !wanted.first().isLetterOrDigit()
                val ends = after == null || !after.isLetterOrDigit() || !wanted.last().isLetterOrDigit()
                if (starts && ends) return true
                at = text.indexOf(wanted, at + 1)
            }
            return false
        }
    }
}

/** Whether every condition of this rule [looks] right, and no exception does. */
fun FilingRule.fits(looks: Looks): Boolean = conditions.all { looks.fits(it) } && exceptions.none { looks.fits(it) }
