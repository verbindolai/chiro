package chiro.core.intake

import chiro.core.filing.FilingRules
import chiro.core.journal.FilingRecord
import chiro.core.journal.SourceResult
import chiro.core.plan.CreateFolder
import chiro.core.plan.Move
import chiro.core.plan.Plan
import chiro.core.plan.SetMetadata
import chiro.core.text.NoteText
import chiro.core.util.Ulid
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import java.time.Instant
import kotlin.math.round

/**
 * What the owner's filings say about the suggestions: one [FilingRecord] for each document an
 * applied [Plan] of theirs takes out of the inbox. Every value is a number, a yes or no, or one of a
 * fixed set of words: nothing the document or its notes say gets into a record.
 */
internal class FilingRecorder(
    private val vault: Path,
    private val suggestions: SuggestionStore,
    /** The folders created since an instant, by the journal. */
    private val createdSince: (Instant) -> Set<String>,
) {
    /** The records of [plan], applied to [before]. */
    fun records(
        plan: Plan,
        before: VaultSnapshot,
    ): List<FilingRecord> {
        if (plan.by != USER) return emptyList()
        val created = plan.ops.filterIsInstance<CreateFolder>().mapTo(mutableSetOf()) { it.path }
        val filed =
            plan.ops
                .filterIsInstance<SetMetadata>()
                .filter { "status" in it.unset }
                .associateBy { it.doc }
        return plan.ops.filterIsInstance<Move>().mapNotNull { move ->
            val document = before.document(move.doc)?.takeIf { it.location.zone == Location.Zone.INBOX }
            val target = Location.of(move.to).takeIf { it.zone == Location.Zone.VAULT }
            val fields = filed[move.doc]
            if (document == null || target == null || fields == null || !Ulid.PATTERN.matches(move.doc)) {
                null
            } else {
                record(move, target, fields.set, document.meta, created)
            }
        }
    }

    private fun record(
        move: Move,
        target: Location,
        filed: Map<String, JsonElement>,
        meta: NotesMeta,
        created: Set<String>,
    ): FilingRecord {
        val kept = suggestions.get(move.doc)
        val home =
            move.to
                .split('/')
                .take(3)
                .joinToString("/")
        val new =
            home in created ||
                kept?.let { runCatching { home in createdSince(Instant.parse(it.at)) }.getOrDefault(false) } == true
        return FilingRecord(
            doc = move.doc,
            source = meta.source?.substringBefore(':')?.let { if (it in SOURCES) it else OTHER },
            text = kept?.text,
            folder = target.id?.code,
            existed = !new,
            builtin = kept?.builtin?.let { result(it, target, new, filed) },
            classifier = kept?.classifier?.let { result(it, target, new, filed) },
            rule = ruled(meta, kept)?.let { result(it, target, new, filed) },
            version = kept?.version?.takeIf { PLAIN.matches(it) },
        )
    }

    /**
     * What the owner's rules filled in, as the notes file says; null when no rule fitted. It does not
     * say whose a tag is, so of the tags only those count that no other source gave.
     */
    private fun ruled(
        meta: NotesMeta,
        kept: KeptSuggestion?,
    ): Said? {
        val s = Inbox.suggestion(meta)
        if (s.byRule.isEmpty()) return null
        val others = kept?.let { it.builtin.tags + it.classifier?.tags.orEmpty() + s.client?.tags.orEmpty() }
        return Said(
            folder = s.folder.takeIf { FilingRules.FOLDER in s.byRule },
            type = s.type.takeIf { FilingRules.TYPE in s.byRule },
            correspondent = s.correspondent.takeIf { FilingRules.CORRESPONDENT in s.byRule },
            tags = if (others == null || FilingRules.TAGS !in s.byRule) emptyList() else s.tags - others.toSet(),
        )
    }

    private fun result(
        said: Said,
        target: Location,
        new: Boolean,
        filed: Map<String, JsonElement>,
    ): SourceResult {
        // Under its number or name of now: a folder renamed or renumbered since is the same folder.
        val place =
            said.folder?.let { Location.of(if (said.newFolder) it else JohnnyDecimal.current(vault, it)) }
        val sealed = said.within?.let { Location.of(it) }
        val category = place?.category ?: sealed?.category

        fun value(key: String) = (filed[key] as? JsonPrimitive)?.contentOrNull?.trim()

        fun right(
            suggested: String?,
            key: String,
        ): Boolean? = suggested?.let { NoteText.inert(it).trim() == value(key) }
        val tags = (filed["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return SourceResult(
            folder = place?.id?.code,
            newFolder = said.newFolder.takeIf { said.folder != null },
            within = sealed?.number,
            similarity = said.similarity?.let { round(it * 100) / 100 },
            logic = said.logic?.id,
            model = said.model?.takeIf { PLAIN.matches(it) },
            folderRight = place?.let { sameFolder(it, said.newFolder, target, new) },
            categoryRight = category?.let { it.number == target.category?.number },
            typeRight = right(said.type, "type"),
            correspondentRight = right(said.correspondent, "correspondent"),
            titleRight = right(said.title, "title"),
            dateRight = right(said.date, "date"),
            tagsRight = said.tags.takeIf { it.isNotEmpty() }?.all { NoteText.inert(it).trim() in tags },
        )
    }

    /** A new folder may have got another number when it was made, or a better name from the owner. */
    private fun sameFolder(
        suggested: Location,
        suggestedNew: Boolean,
        target: Location,
        new: Boolean,
    ): Boolean {
        val a = suggested.id ?: return false
        val b = target.id ?: return false
        if (!suggestedNew) return a.code == b.code
        return a.category == b.category && (a.name == b.name || (new && a.number == b.number))
    }

    private companion object {
        const val USER = "user"
        const val OTHER = "other"

        /** `source` without who it was: the owner can write anything there, and a mirror has a name. */
        val SOURCES = setOf("upload", "import", "scanner", "cli", "external", "mirror", "client")

        /** A version or a model id, as they are written. */
        val PLAIN = Regex("""[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,99}""")
    }
}
