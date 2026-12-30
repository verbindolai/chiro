package chiro.server.web

import chiro.core.approval.ApprovalRequest
import chiro.core.clients.ClientRegistry
import chiro.core.filing.FilingRules
import chiro.core.intake.Capture
import chiro.core.intake.Filing
import chiro.core.intake.Inbox
import chiro.core.plan.Encrypt
import chiro.core.text.FileKinds
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import chiro.server.nextStep
import chiro.server.recordDecision
import chiro.server.recordHourEnded
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.time.LocalDate

@Serializable
data class Suggestion(
    val folder: String? = null,
    val newFolder: Boolean = false,
    val title: String? = null,
    val date: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val by: String? = null,
    /** What the cloud classifier answered beside the folder, taken or not; its tags are those it added. */
    val classifier: SuggestedValues? = null,
    /** The rules' values where the classifier's or the client's took their place. */
    val rules: SuggestedValues? = null,
    /** What the client that added the document gave with it, taken or not. */
    val client: SuggestedValues? = null,
    /** The owner's filing rules' names by the field they decided: `folder`, `type`, `correspondent`, `tags`. */
    val byRule: Map<String, String> = emptyMap(),
)

/** A suggestion's fields as one side gave them. */
@Serializable
data class SuggestedValues(
    val type: String? = null,
    val title: String? = null,
    val correspondent: String? = null,
    val tags: List<String> = emptyList(),
    val folder: String? = null,
) {
    companion object {
        /** The `suggested_<side>_*` keys of a suggestion, or null when it has none. */
        fun of(
            suggestion: Map<String, Any?>,
            side: String,
        ): SuggestedValues? =
            SuggestedValues(
                type = suggestion["${side}_type"]?.toString(),
                title = suggestion["${side}_title"]?.toString(),
                correspondent = suggestion["${side}_correspondent"]?.toString(),
                tags = (suggestion["${side}_tags"] as? List<*>)?.map { it.toString() }.orEmpty(),
                folder = suggestion["${side}_path"]?.toString(),
            ).takeUnless { it == SuggestedValues() }
    }
}

@Serializable
data class InboxDoc(
    val doc: DocSummary,
    /** It has its notes file and suggestion; a file that just came in has neither for a moment. */
    val adopted: Boolean,
    val suggestion: Suggestion? = null,
    val ocr: Boolean? = null,
    val pages: Int? = null,
    val size: Long? = null,
    /** Its `source`, such as `upload`, `mirror:laptop` or `client:<id>`. */
    val source: String? = null,
    /** Who brought it in, by name, for a client or a mirror; null for the owner's own. */
    val addedBy: String? = null,
    /** What chiro still does with it: `text` while OCR reads it, `suggestion` until the classifier's review. */
    val waiting: String? = null,
    /** chiro cannot read this kind of file: no check has seen its content, and "Accept all" leaves it. */
    val opaque: Boolean = false,
)

@Serializable
data class InboxAnswer(
    val documents: List<InboxDoc>,
    /** Every ID folder, for the folder field. */
    val folders: List<String>,
    /** Every category, where a new ID may go. */
    val categories: List<String>,
    val tiers: List<String>,
    /** OCR or the classifier works on documents in the background: a better suggestion is on the way. */
    val working: Boolean = false,
)

@Serializable
data class FileRequest(
    val folder: String,
    val title: String,
    val date: String,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    /** The tier of a new ID folder; null: it inherits its category's. */
    val folderTier: String? = null,
)

/** The documents the owner changed in the inbox and has not filed yet, by id; an empty folder keeps one there. */
@Serializable
data class AcceptRequest(
    val edited: Map<String, FileRequest> = emptyMap(),
)

@Serializable
data class FileAnswer(
    val plan: PlanView,
    /** Applied at once; false when the plan has risks and waits for you. */
    val applied: Boolean,
    val message: String? = null,
)

@Serializable
data class DecideRequest(
    val action: String,
)

@Serializable
data class ApprovalView(
    val id: String,
    val client: String,
    val clientName: String,
    val doc: String,
    val docTitle: String? = null,
    val pages: String? = null,
    val tier: String,
    val reasons: List<String>,
    val redacted: Boolean,
    val created: String,
    val expires: String,
    val status: String,
    val scope: String? = null,
    val decided: String? = null,
    val flagged: Boolean,
    /** Exactly what the client would get, while the request waits. */
    val payload: String? = null,
    /** `read`, a document's text, or `reveal`, values in clear. */
    val kind: String = ApprovalRequest.READ,
    /** For `reveal`: the placeholders whose values it would show. */
    val placeholders: List<String>? = null,
    /** For `reveal`: the client's trust, `cloud` or `local`. */
    val trust: String? = null,
    /** Whether "this client for an hour" may be chosen: never for flagged documents or values in clear. */
    val hourAllowed: Boolean = true,
    /** Waiting, but its client's hour lets it pass on the next try: it needs no answer while that runs. */
    val covered: Boolean = false,
)

/** An hour in which a client reads without asking. */
@Serializable
data class HourView(
    val client: String,
    val clientName: String,
    val until: String,
)

/** The inbox and the approval requests: what waits for the owner. */
internal fun Route.inboxRoutes(context: OwnerContext) {
    get("/inbox") {
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        val resolver = context.resolver(snapshot)
        val clients = runCatching { ClientRegistry.of(snapshot).clients.associateBy { it.by } }.getOrDefault(emptyMap())
        val ocr = context.ocr()
        val reading = ocr?.left.orEmpty()
        val reviewing = context.reviews?.pending.orEmpty()
        val documents =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.INBOX }
                .sortedBy { it.path }
                .map { d ->
                    val s = d.meta.suggestion
                    InboxDoc(
                        doc = summary(d, resolver),
                        adopted = d.notesPath != null && d.meta.id != null,
                        suggestion =
                            s.takeIf { it.isNotEmpty() }?.let {
                                // Made before its folder was renamed: the folder with its number now.
                                val folder =
                                    it["path"]?.toString()?.let { p ->
                                        JohnnyDecimal.current(context.vault.vault, p)
                                    }
                                Suggestion(
                                    folder = folder,
                                    newFolder =
                                        it["new_folder"] == true &&
                                            folder?.let { f -> !Files.isDirectory(context.vault.vault.resolve(f)) } !=
                                            false,
                                    title = it["title"]?.toString(),
                                    date = it["date"]?.toString(),
                                    correspondent = it["correspondent"]?.toString(),
                                    type = it["type"]?.toString(),
                                    tags = (it["tags"] as? List<*>)?.map { t -> t.toString() }.orEmpty(),
                                    by = it["by"]?.toString()?.let { by -> clients[by]?.name ?: by },
                                    classifier = SuggestedValues.of(it, Inbox.CLASSIFIER),
                                    rules = SuggestedValues.of(it, Inbox.RULES),
                                    client = SuggestedValues.of(it, Inbox.CLIENT),
                                    byRule =
                                        Inbox.suggestion(d.meta).byRule.mapKeys { (field, _) ->
                                            if (field == FilingRules.FOLDER) "folder" else field
                                        },
                                )
                            },
                        ocr = d.meta.ocr,
                        pages = (d.meta.raw["pages"] as? Number)?.toInt(),
                        size = runCatching { Files.size(context.vault.vault.resolve(d.path)) }.getOrNull(),
                        source = d.meta.source,
                        addedBy =
                            d.meta.source?.let { source ->
                                when {
                                    source.startsWith("client:") -> clients[source]?.name ?: "a deleted client"
                                    source.startsWith("mirror:") -> "mirror ${source.removePrefix("mirror:")}"
                                    else -> null
                                }
                            },
                        waiting =
                            when (d.meta.id) {
                                in reading -> "text"
                                in reviewing -> "suggestion"
                                else -> null
                            },
                        opaque = FileKinds.opaque(d.fileName),
                    )
                }
        val folders = folderPaths(snapshot)
        call.respond(
            InboxAnswer(
                documents,
                folders.filter { Location.of(it).id != null },
                folders.filter { Location.of(it).let { l -> l.category != null && l.id == null } },
                policies.tiers.dropLast(0).map { it.id },
                working = ocr?.busy == true || documents.any { it.waiting != null },
            ),
        )
    }
    // Capture: a file from the browser or the phone's camera into the inbox.
    post("/inbox/upload") {
        val name = captureName(call.request.queryParameters["name"].orEmpty())
        // Reading the file, its check and the plan take seconds for a large PDF: never on the event loop.
        val answer = withContext(Dispatchers.IO) { capture(context, call, name) }
        call.respond(answer)
    }
    post("/inbox/intake") {
        val adopted =
            withContext(Dispatchers.IO) { Inbox(context.vault, context.classifier(), context.reviews).intake() }
        context.ocr()?.wake()
        call.respond(Done(message = if (adopted.isEmpty()) "No new files." else "Read ${adopted.size} new file(s)."))
    }
    post("/inbox/accept-all") {
        val snapshot = context.snapshot()
        val edited =
            call.receive<AcceptRequest>().edited.mapNotNull { (id, r) ->
                // One filed or trashed meanwhile is no longer asked about.
                val document =
                    snapshot.document(id)?.takeIf { it.location.zone == Location.Zone.INBOX }
                        ?: return@mapNotNull null
                val filing =
                    if (r.folder.isBlank()) {
                        null
                    } else {
                        try {
                            filing(context, snapshot, r)
                        } catch (e: ApiException) {
                            throw ApiException(e.status, "${document.fileName}: ${e.message}")
                        }
                    }
                id to filing
            }
        val plan =
            proposing {
                Inbox(context.vault).acceptAll(waiting = context.stillRead(), edited = edited.toMap())
            }
        call.respond(PlanHolder(plan?.let { planView(context, context.snapshot(), it) }))
    }
    post("/inbox/{id}/file") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        if (document.location.zone != Location.Zone.INBOX) {
            throw ApiException(HttpStatusCode.Conflict, "${document.fileName} is not in the inbox any more.")
        }
        val r = call.receive<FileRequest>()
        val filing = filing(context, snapshot, r)
        val plan =
            proposing {
                try {
                    Inbox(context.vault).file(document.meta.id!!, filing)
                } catch (e: IllegalArgumentException) {
                    throw ApiException(HttpStatusCode.Conflict, e.message ?: "The document could not be filed.")
                }
            }
        // The form was the review; a plan with risks (a looser tier, a held document) waits for a second look.
        if (plan.risks.isNotEmpty()) {
            return@post call.respond(FileAnswer(planView(context, context.snapshot(), plan), applied = false))
        }
        val view = planView(context, context.snapshot(), plan)
        context.vault.apply(plan.id)
        // Filed into an encrypted tier: the file is an age file now, and the answer says so.
        val encrypted = if (plan.ops.any { it is Encrypt }) " It is encrypted: chiro can no longer read it." else ""
        call.respond(
            FileAnswer(
                view,
                applied = true,
                message = "Filed “${filing.title}” in ${filing.folder.substringAfterLast('/')}.$encrypted",
            ),
        )
    }

    get("/approvals") {
        val snapshot = context.snapshot()
        val docs = snapshot.documents.associateBy { it.meta.id }
        call.respond(
            context.approvals.recent().map { r ->
                ApprovalView(
                    id = r.id,
                    client = r.client,
                    clientName = r.clientName,
                    doc = r.doc,
                    docTitle = docs[r.doc]?.let { it.meta.title ?: it.fileName },
                    pages = r.pages,
                    tier = r.tier,
                    reasons = r.reasons,
                    redacted = r.redacted,
                    created = r.created,
                    expires = r.expires,
                    status = r.status,
                    scope = r.scope,
                    decided = r.decided,
                    flagged = r.flagged,
                    payload = if (r.status == ApprovalRequest.PENDING) context.approvals.payload(r.id) else null,
                    kind = r.kind,
                    placeholders = r.placeholders,
                    trust = r.trust,
                    hourAllowed = r.hourAllowed,
                    covered = r.status == ApprovalRequest.PENDING && context.approvals.covered(r),
                )
            },
        )
    }
    get("/approvals/hours") {
        val clients = ClientRegistry.of(context.snapshot()).clients
        call.respond(context.approvals.hours(clients).map { (c, hour) -> HourView(c.id, c.name, hour.until) })
    }
    post("/approvals/hours/{client}/end") {
        val id = call.parameters["client"].orEmpty()
        val client = ClientRegistry.of(context.snapshot()).clients.firstOrNull { it.id == id }
        val ended =
            client?.let { context.approvals.endHour(it) }
                ?: throw ApiException(HttpStatusCode.Conflict, "No hour runs for this client any more.")
        recordHourEnded(context.vault, ended)
        call.respond(Done(message = "Ended ${client.name}'s hour. Its next read that needs your approval asks again."))
    }
    post("/approvals/{id}") {
        val id = call.parameters["id"].orEmpty()
        val (approve, scope) =
            when (call.receive<DecideRequest>().action) {
                "once" -> true to ApprovalRequest.ONCE
                "hour" -> true to ApprovalRequest.HOUR
                "deny" -> false to ApprovalRequest.ONCE
                else -> throw ApiException(HttpStatusCode.BadRequest, "Approve once, approve for an hour, or deny.")
            }
        val decided =
            try {
                context.approvals.decide(id, approve, scope)
            } catch (e: IllegalArgumentException) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: "The request could not be decided.")
            }
        recordDecision(context.vault, decided)
        val what =
            when {
                !approve -> "Denied."
                scope == ApprovalRequest.HOUR -> "Approved ${decided.clientName} for an hour."
                decided.reveal -> "Approved these values, once."
                else -> "Approved this request."
            }
        // A denied client is told no and gets nothing; only an approval gives it something on its next try.
        call.respond(Done(message = "$what ${nextStep(decided)}"))
    }
}

/** What the inbox's form holds, checked, as a filing; what is wrong with it is told to the owner. */
private fun filing(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    r: FileRequest,
): Filing {
    val folder = r.folder.trim().trim('/')
    if (folder.isEmpty() || folder.split('/').any { it.isBlank() || it == "." || it == ".." }) {
        throw ApiException(HttpStatusCode.BadRequest, "Pick a folder to file the document in.")
    }
    val date =
        runCatching { LocalDate.parse(r.date.trim()) }.getOrNull()
            ?: throw ApiException(HttpStatusCode.BadRequest, DATE)
    if (r.title.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "A document needs a title.")
    val policies = context.policies(snapshot)
    r.folderTier?.let { if (!policies.isKnown(it)) throw OwnerContext.noTier(policies, it) }
    return Filing(
        folder = folder,
        title = r.title.trim(),
        date = date,
        correspondent = r.correspondent?.trim()?.ifEmpty { null },
        type = r.type?.trim()?.ifEmpty { null },
        tags =
            r.tags
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
        createFolder = !Files.isDirectory(context.vault.vault.resolve(folder)),
    ).let { base -> r.folderTier?.let { base.copy(folderTier = it) } ?: base }
}

@Serializable
data class CaptureAnswer(
    val id: String? = null,
    val name: String,
    /** The folder chiro suggests for it, if any. */
    val folder: String? = null,
    /** What the import's check found (flags), shown with it. */
    val notes: List<String> = emptyList(),
    val message: String,
    /** The classifier has yet to say where it belongs; [folder] is null until then. */
    val pending: Boolean = false,
)

/** What `POST /inbox/upload` does: the file received into a staging folder, imported into the inbox. */
private suspend fun capture(
    context: OwnerContext,
    call: io.ktor.server.application.ApplicationCall,
    name: String,
): CaptureAnswer {
    val capture = Capture(context.vault, context.imports.root, context.classifier, context.ocr, context.reviews)
    val captured =
        capturing {
            capture.staged { staging ->
                receiveFile(call, staging.resolve(name), Capture.MAX)
                proposing { capture.take(staging, name) }
            }
        }
    return CaptureAnswer(
        id = captured.id,
        name = captured.name,
        folder = captured.folder,
        notes = captured.notes,
        message = captured.message,
        pending = captured.pending,
    )
}

/** [block], with a file chiro does not take answered as the web app shows it. */
internal inline fun <T> capturing(block: () -> T): T =
    try {
        block()
    } catch (e: Capture.Refused) {
        throw ApiException(status(e.reason), e.message ?: "chiro does not take this file.")
    }

/** The HTTP status for a file chiro does not take. */
internal fun status(reason: Capture.Reason): HttpStatusCode =
    when (reason) {
        Capture.Reason.NAME, Capture.Reason.EMPTY -> HttpStatusCode.BadRequest
        Capture.Reason.TYPE -> HttpStatusCode.UnsupportedMediaType
        Capture.Reason.TOO_LARGE -> HttpStatusCode.PayloadTooLarge
        Capture.Reason.DUPLICATE -> HttpStatusCode.Conflict
        Capture.Reason.NOT_TAKEN -> HttpStatusCode.UnprocessableEntity
    }

/** The file's own name, as the owner's browser gives it: no folder, no hidden file, a type an import takes. */
private fun captureName(raw: String): String = capturing { Capture.name(raw, owner = true) }

/** Streams the request's body into [file], at most [max] bytes; how many it wrote. */
internal suspend fun receiveFile(
    call: io.ktor.server.application.ApplicationCall,
    file: java.nio.file.Path,
    max: Long,
): Long {
    var written = 0L
    call.receiveChannel().toInputStream().use { input ->
        Files.newOutputStream(file).use { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                written += n
                if (written > max) throw Capture.tooLarge(max)
                out.write(buffer, 0, n)
            }
        }
    }
    return written
}

/** Every folder of the filed area that exists on disk: areas, categories and IDs. */
internal fun folderPaths(snapshot: VaultSnapshot): List<String> {
    val folders = sortedSetOf<String>()
    snapshot.folderNotes.keys
        .filter { Location.of(it).zone == Location.Zone.VAULT }
        .forEach { folders += Location.of(it).chain }
    snapshot.documents
        .filter { it.location.zone == Location.Zone.VAULT }
        .forEach { folders += it.location.chain }
    return folders.filter { Files.isDirectory(snapshot.root.resolve(it)) }
}

/** The inbox documents OCR or the classifier still works on, by id: "Accept all" leaves them out. */
private fun OwnerContext.stillRead(): Set<String> = ocr()?.left.orEmpty() + reviews?.pending.orEmpty()
