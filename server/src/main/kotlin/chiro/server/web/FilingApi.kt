package chiro.server.web

import chiro.core.clients.ClientRegistry
import chiro.core.clients.Tokens
import chiro.core.filing.Condition
import chiro.core.filing.FilingPreview
import chiro.core.filing.FilingRule
import chiro.core.filing.FilingRules
import chiro.core.filing.Where
import chiro.core.intake.Suggester
import chiro.core.journal.JournalEvent
import chiro.core.mirror.MirrorRegistry
import chiro.core.util.Ulid
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class ConditionView(
    /** `head`, `text` or `added_by`. */
    val where: String,
    val any: List<String>,
)

@Serializable
data class FilingRuleView(
    /** Null for a rule that is new. */
    val id: String? = null,
    val name: String,
    val conditions: List<ConditionView>,
    val exceptions: List<ConditionView> = emptyList(),
    /** The ID folder's path in the vault as it is now; null for none, or one that is gone. */
    val folder: String? = null,
    /** The number the file has: also where no folder has it any more. */
    val number: String? = null,
    val type: String? = null,
    val correspondent: String? = null,
    val tags: List<String> = emptyList(),
    /** The folder's tier gives cloud clients nothing: what the rule fits never goes to the classifier. */
    val local: Boolean = false,
)

/** Who can add documents, for a rule's condition. */
@Serializable
data class AddedByView(
    val value: String,
    val name: String,
)

@Serializable
data class FilingAnswer(
    val rules: List<FilingRuleView>,
    /** The SHA-256 of the file the rules were read from; empty without one. */
    val version: String,
    /** Why chiro cannot use the file; then nothing can be saved here. */
    val broken: String? = null,
    val addedBy: List<AddedByView>,
    /** The cloud classifier is on. */
    val classifier: Boolean,
)

@Serializable
data class FilingSave(
    val version: String,
    /** Every rule, in order. */
    val rules: List<FilingRuleView>,
)

@Serializable
data class FilingPreviewRequest(
    val rule: FilingRuleView,
    /** The inbox document the rule is made from. */
    val doc: String? = null,
)

@Serializable
data class FiledView(
    val id: String,
    val title: String,
    val folder: String,
)

@Serializable
data class FilingPreviewAnswer(
    val matches: Int,
    /** Of them, those already in the rule's folder. */
    val inFolder: Int,
    /** Some of those that are elsewhere. */
    val elsewhere: List<FiledView>,
    /** Filed documents that could be checked by title and correspondent only. */
    val byTitle: Int,
    /** Of those, the encrypted ones. */
    val encrypted: Int,
    /** Whether the rule fits the document it is made from. */
    val fitsDoc: Boolean? = null,
    val local: Boolean,
)

private const val CHANGED = "The rules changed meanwhile. Load the page again."

/** The owner's filing rules (`filing.yaml`). No client and no plan of one gets here. */
internal fun Route.filingRoutes(context: OwnerContext) {
    get("/filing/rules") {
        call.respond(answer(context, context.snapshot()))
    }
    put("/filing/rules") {
        val request = call.receive<FilingSave>()
        withContext(Dispatchers.IO) {
            save(context, request)
            // The answer, and the next new document, know the file as it is now.
            context.vault.sync()
        }
        call.respond(answer(context, context.snapshot()))
    }
    // Reads only; a POST for its body.
    post("/filing/rules/preview") {
        val request = call.receive<FilingPreviewRequest>()
        val snapshot = context.snapshot()
        val rule = checked(request.rule)
        val document = request.doc?.let { snapshot.document(it) }?.takeIf { it.location.zone == Location.Zone.INBOX }
        val answer =
            withContext(Dispatchers.IO) {
                val preview = FilingPreview(context.vault)
                val result = preview.of(rule, snapshot)
                val folder = rule.folder?.let { FilingRules.folderOf(it, Suggester.folders(snapshot)) }
                val (there, elsewhere) = result.fits.partition { folder == null || it.location.folder == folder }
                FilingPreviewAnswer(
                    matches = result.fits.size,
                    inFolder = if (folder == null) 0 else there.size,
                    elsewhere =
                        elsewhere.sortedByDescending { it.meta.date }.take(SHOWN).map {
                            FiledView(it.meta.id!!, it.meta.title ?: it.fileName, it.location.folder)
                        },
                    byTitle = result.byTitle,
                    encrypted = if (result.byTitle == 0) 0 else Suggester.filed(snapshot).count { it.meta.encrypted },
                    fitsDoc = document?.let { preview.fits(rule, it) },
                    local = folder != null && deniesCloud(context, snapshot, folder),
                )
            }
        call.respond(answer)
    }
}

/** How many documents that lie elsewhere the preview names. */
private const val SHOWN = 5

private fun answer(
    context: OwnerContext,
    snapshot: VaultSnapshot,
): FilingAnswer {
    val file = FilingRules.path(snapshot)?.let { snapshot.root.resolve(it) }
    val rules = FilingRules.of(snapshot)
    val folders = Suggester.folders(snapshot)
    return FilingAnswer(
        rules =
            rules.rules.map { rule ->
                val folder = rule.folder?.let { FilingRules.folderOf(it, folders) }
                FilingRuleView(
                    id = rule.id,
                    name = rule.name,
                    conditions = rule.conditions.map { ConditionView(it.where.wire, it.any) },
                    exceptions = rule.exceptions.map { ConditionView(it.where.wire, it.any) },
                    folder = folder,
                    number = rule.folder,
                    type = rule.type,
                    correspondent = rule.correspondent,
                    tags = rule.tags,
                    local = folder != null && deniesCloud(context, snapshot, folder),
                )
            },
        version = file?.let { Tokens.sha256(it.toFile().readText()) }.orEmpty(),
        broken = rules.broken,
        addedBy =
            listOf(AddedByView(FilingRules.YOU, "you")) +
                runCatching { ClientRegistry.of(snapshot).clients }
                    .getOrDefault(emptyList())
                    .filter { it.revoked == null && it.addToInbox }
                    .map { AddedByView(it.by, it.name) } +
                runCatching { MirrorRegistry.of(snapshot).mirrors }
                    .getOrDefault(emptyList())
                    .filter { it.revoked == null }
                    .map { AddedByView("mirror:${it.name}", "mirror ${it.name}") },
        classifier = context.classifier() != null,
    )
}

private fun deniesCloud(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    folder: String,
): Boolean = context.policies(snapshot).deniesCloud(context.resolver(snapshot).folderTier(folder))

/** What the form holds as a rule; what is wrong with it is told to the owner. */
private fun checked(view: FilingRuleView): FilingRule {
    fun conditions(of: List<ConditionView>) =
        of.map { c ->
            Condition(
                Where.entries.firstOrNull { it.wire == c.where }
                    ?: throw ApiException(HttpStatusCode.BadRequest, "A rule cannot look there."),
                c.any
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct(),
            )
        }
    val rule =
        FilingRule(
            name = view.name.trim(),
            conditions = conditions(view.conditions),
            exceptions = conditions(view.exceptions),
            folder =
                view.folder?.trim()?.trim('/')?.ifEmpty { null }?.let {
                    Location.of(it).takeIf { place -> place.id != null }?.number
                        ?: throw ApiException(HttpStatusCode.BadRequest, "Pick an ID folder, such as 41.02.")
                } ?: view.number,
            type = view.type?.trim()?.ifEmpty { null },
            correspondent = view.correspondent?.trim()?.ifEmpty { null },
            tags =
                view.tags
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct(),
            id = view.id,
        )
    FilingRules.problem(rule)?.let { throw ApiException(HttpStatusCode.BadRequest, it) }
    return rule
}

private fun save(
    context: OwnerContext,
    request: FilingSave,
) {
    if (request.rules.size > FilingRules.MAX_RULES) {
        throw ApiException(HttpStatusCode.BadRequest, "chiro takes at most ${FilingRules.MAX_RULES} rules.")
    }
    val rules = request.rules.map(::checked)
    context.vault.changeSystemFile(FilingRules.FILE) { text, snapshot ->
        if (!Tokens.sameHash(text?.let(Tokens::sha256).orEmpty(), request.version)) {
            throw ApiException(HttpStatusCode.Conflict, CHANGED)
        }
        val before =
            try {
                text?.let(FilingRules::parse)?.rules.orEmpty()
            } catch (e: Exception) {
                throw ApiException(
                    HttpStatusCode.Conflict,
                    "chiro cannot read filing.yaml, so it does not write over it: ${e.message}",
                )
            }
        val folders = Suggester.folders(snapshot)
        for (rule in rules) {
            val number = rule.folder ?: continue
            // One whose folder went away since stays as it is: it must not stand in the way of the others.
            if (FilingRules.folderOf(number, folders) == null &&
                before.none { it.id == rule.id && it.folder == number }
            ) {
                throw ApiException(HttpStatusCode.BadRequest, "“${rule.name}”: there is no folder $number.")
            }
        }
        val next = rules.map { if (it.id == null) it.copy(id = Ulid.next()) else it }
        if (next == before) return@changeSystemFile text to emptyList()
        val chiro = snapshot.systemFiles.first { it.endsWith("/policies.yaml") }.substringBeforeLast('/')
        FilingRules.write(next) to
            listOf(
                JournalEvent(
                    type = JournalEvent.FILING_CHANGED,
                    by = "user",
                    path = "$chiro/${FilingRules.FILE}",
                    change = if (text == null) "created" else "edited",
                ),
            )
    }
}
