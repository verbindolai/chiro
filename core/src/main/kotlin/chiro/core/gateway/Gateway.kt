package chiro.core.gateway

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.clients.ApiClient
import chiro.core.clients.Tokens
import chiro.core.intake.SuggestedFields
import chiro.core.journal.AuditRecord
import chiro.core.plan.CreateNote
import chiro.core.plan.EditNote
import chiro.core.plan.Move
import chiro.core.plan.PlanRejected
import chiro.core.plan.Rename
import chiro.core.plan.SetMetadata
import chiro.core.plan.Trash
import chiro.core.policy.ListedMetadata
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.redaction.GatewayRedaction
import chiro.core.redaction.NotAnalysed
import chiro.core.redaction.Placeholders
import chiro.core.redaction.Replaced
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Filed
import chiro.core.vault.Flags
import chiro.core.vault.FolderNote
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.readText

/** What a tool call answers: one text for the client; [isError] for bad arguments or a document it may not have. */
data class ToolOutput(
    val text: String,
    val isError: Boolean = false,
    /** Set when the answer waits for your approval: the protocol layer may ask the client to open [ApprovalPrompt.url]. */
    val approval: ApprovalPrompt? = null,
)

/**
 * A tool call's answer with what chiro decided about it, for a caller inside chiro (the Chat page's
 * loop), which shows the owner what a model read. The client itself only ever gets [output].
 */
data class ToolAnswer(
    val output: ToolOutput,
    /** The request's id in the audit log. */
    val request: String,
    /** `released`, `redacted`, `approved`, `approval_required`, `hidden`, `failed` and the like. */
    val decision: String,
    /** The one document the call was about. */
    val doc: String? = null,
    /** For a list (search, browse, recent): the documents it named. */
    val docs: List<String>? = null,
    /** For `plan_changes` and `get_plan`: the plan. */
    val plan: String? = null,
    /** The approval request the answer waits for, used or was declined by. */
    val approval: String? = null,
)

/** Where a client's user approves a waiting request (MCP URL-mode elicitation). */
data class ApprovalPrompt(
    val id: String,
    val url: String,
    val message: String,
)

/**
 * The read-only AI gateway's tools, free of any MCP SDK: the server's adapter maps
 * them onto the protocol. Every call passes the [Gate] for its client, and every request is one
 * record in the audit log, written before the answer leaves; when the record
 * cannot be written, nothing leaves.
 */
class Gateway(
    private val service: VaultService,
    private val clock: Clock = Clock.systemUTC(),
    /**
     * Redaction for cloud clients: with it, Redacted documents are released
     * redacted; without it (no PII detector), they stay hidden and the limit is capped.
     */
    private val redaction: GatewayRedaction? = null,
    /** What each client was given in the last hour (`bulk_brake`). */
    private val brake: BulkBrake = BulkBrake(clock),
    /** Approval requests and grants; without them, a waiting document's answer is final. */
    private val approvals: Approvals? = null,
    /** Pushes a waiting request to you. */
    private val notifier: Notifier? = null,
    /**
     * Where clients and pushes reach the approval page, and the owner the web app, e.g.
     * `https://chiro.example.ts.net` (`CHIRO_PUBLIC_URL`). With it, every document the gateway
     * lists or returns carries a `link` to its page in the web app.
     */
    private val publicUrl: String? = null,
    /** Adding documents to the inbox; without it, no client is offered `add_to_inbox`. */
    private val inbox: ClientInbox? = null,
) {
    private val base = publicUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    /** Every tool chiro has; [toolsFor] is what one client is offered. */
    val tools: List<ToolSpec> get() =
        GatewayTools.TOOLS + GatewayTools.REVEAL_SPEC + PlanTools.SPECS +
            GatewayTools.INBOX_SPEC

    /**
     * The read tools; `reveal` for a client that may ask for values in clear; the plan
     * tools for a client whose `write_mode` lets it propose.
     */
    fun toolsFor(client: ApiClient): List<ToolSpec> =
        GatewayTools.TOOLS + listOfNotNull(GatewayTools.REVEAL_SPEC.takeIf { mayReveal(client) }) +
            (if (PlanTools.writes(client)) PlanTools.SPECS else emptyList()) +
            listOfNotNull(GatewayTools.INBOX_SPEC.takeIf { mayAddToInbox(client) })

    /** Whether [client] is offered `add_to_inbox`: its switch is on, and this server takes documents from clients. */
    private fun mayAddToInbox(client: ApiClient): Boolean = inbox != null && client.addToInbox

    /**
     * Whether [client] could ever reveal a value: chiro redacts and asks for approvals, and a tier
     * within its limit releases redacted text to its trust and says `reveal: approve`.
     */
    private fun mayReveal(client: ApiClient): Boolean {
        if (redaction == null || approvals == null) return false
        val policies = runCatching { service.snapshot?.let { Policies.of(it) } }.getOrNull() ?: return false
        val limit = policies.rank(client.limit(policies, true))
        return policies.tiers.withIndex().any { (rank, tier) ->
            rank <= limit &&
                tier.reveal &&
                client.trust.release(policies, tier.id) in setOf(Release.REDACTED, Release.APPROVE_REDACTED)
        }
    }

    /** One placeholder window per credential: a new token starts new placeholders. */
    private fun window(client: ApiClient): Placeholders? = redaction?.windows?.of("${client.id}:${client.tokenSha256}")

    /**
     * Runs [tool] with [args] for [client]. [address] is where this request reached chiro, for the
     * links an answer gives when `CHIRO_PUBLIC_URL` is not set.
     */
    fun call(
        client: ApiClient,
        tool: String,
        args: JsonObject,
        address: String? = null,
    ): ToolOutput = answer(client, tool, args, address).output

    /**
     * [call], with what chiro decided. [quiet] sends no push for a request or a plan that waits for
     * you: for a caller you already sit in front of, which shows it to you itself.
     */
    fun answer(
        client: ApiClient,
        tool: String,
        args: JsonObject,
        address: String? = null,
        quiet: Boolean = false,
    ): ToolAnswer {
        val request = Ulid.next(clock.instant())
        val replaced = Replaced()
        val outcome =
            try {
                run(client, tool, args, replaced, address, quiet)
            } catch (e: BadArguments) {
                Outcome(ToolOutput(e.message!!, isError = true), FAILED, error = "invalid arguments")
            } catch (e: Exception) {
                log.log(System.Logger.Level.ERROR, "MCP: ${named(tool)} failed for client ${client.name}", e)
                Outcome(ToolOutput(GatewayMessages.FAILED, isError = true), FAILED, error = e.javaClass.simpleName)
            }
        return try {
            audit(client, request, tool, outcome, args)
            // Should this fail, the answer still goes; its placeholders only cannot be revealed.
            runCatching { given(client, replaced, outcome) }
            if (outcome.decision in setOf(RELEASED, REDACTED, APPROVED, REVEALED)) {
                brake.record(
                    client.id,
                    outcome.doc.takeIf { tool == GET_DOCUMENT },
                    outcome.output.text
                        .encodeToByteArray()
                        .size
                        .toLong(),
                )
            }
            ToolAnswer(
                outcome.output,
                request,
                outcome.decision,
                doc = outcome.doc,
                docs = outcome.docs,
                plan = outcome.plan,
                approval = outcome.approval ?: outcome.output.approval?.id,
            )
        } catch (e: Exception) {
            log.log(
                System.Logger.Level.ERROR,
                "MCP: the audit log could not be written, so ${named(tool)} for client ${client.name} answered nothing",
                e,
            )
            ToolAnswer(ToolOutput(GatewayMessages.UNLOGGED, isError = true), request, FAILED)
        }
    }

    /**
     * What [client] may have of each thing the owner points it at, in their order. The gate
     * decides, as for a tool call: pointing at a document releases nothing of it, and what the
     * client may not see has neither an id nor a name here.
     */
    fun referred(
        client: ApiClient,
        references: List<Reference>,
    ): List<Referred> {
        val snapshot = service.snapshot
        val policies = snapshot?.let { runCatching { Policies.of(it) }.getOrNull() }
        if (snapshot == null || policies == null) return references.map { Referred(it, Referred.HIDDEN) }
        val view =
            View(
                snapshot,
                policies,
                Gate(policies, snapshot.folderNotes, client, redaction != null),
                window(client),
                Replaced(),
            )
        return references.map { reference ->
            val hidden = Referred(reference, Referred.HIDDEN)
            when (reference.kind) {
                Reference.DOCUMENT -> {
                    val (document, access) = view.byId(reference.target) ?: return@map hidden
                    when (access) {
                        is Access.Full ->
                            Referred(
                                reference,
                                if (access.redacted) Referred.REDACTED else Referred.FULL,
                                document.meta.id,
                            )
                        is Access.NeedsApproval -> Referred(reference, Referred.APPROVAL, document.meta.id)
                        is Access.Hidden -> hidden
                    }
                }
                Reference.FOLDER -> {
                    val folder = reference.target.trim().trim('/')
                    if (folder !in view.browsable) return@map hidden
                    // Its number, where `browse` finds exactly this folder by it: a number is no
                    // text from the archive. A folder without one goes by its path, as `browse` names it.
                    val found = FolderLookup.Found(folder)
                    val number = Location.of(folder).number?.takeIf { resolveFolder(view, it) == found }
                    Referred(reference, Referred.FULL, number ?: view.name(folder, redaction), view.countBelow(folder))
                }
                else -> hidden
            }
        }
    }

    /** A tool's name for the server log: a client's made-up name stays out of it. */
    private fun named(tool: String): String = if (tool in tools.map { it.name }) tool else "an unknown tool"

    /**
     * Logs a request that is not a tool call, such as `tools/list`, or one the protocol layer
     * refused before a tool ran ([decision] `failed` with [error]).
     */
    fun audit(
        client: ApiClient,
        method: String,
        decision: String = RELEASED,
        error: String? = null,
    ) {
        service.audit()?.append(
            AuditRecord(
                by = client.by,
                request = Ulid.next(clock.instant()),
                tool = method,
                decision = decision,
                error = error,
            ),
        )
    }

    /**
     * Keeps in the client's placeholder window what this answer gave it: for each
     * document, the placeholders its redaction put into the part of the answer about that
     * document, and what each replaced there. Only these can be revealed later.
     */
    private fun given(
        client: ApiClient,
        replaced: Replaced,
        outcome: Outcome,
    ) {
        val all = replaced.all()
        if (all.isEmpty()) return
        val placeholders = window(client) ?: return
        // The note's examples are no placeholders the client was given.
        val text = outcome.output.text.replace(GatewayMessages.REDACTED_NOTE, "")
        // A list's entries each belong to their document; a document's answer belongs to it alone.
        val entries =
            if (outcome.doc != null) {
                emptyMap()
            } else {
                runCatching { Json.parseToJsonElement(text) }
                    .getOrNull()
                    ?.let { entriesOf(it) }
                    .orEmpty()
                    .groupBy({ it["id"].let { id -> (id as? JsonPrimitive)?.content } }, { it.toString() })
            }
        for ((doc, byPlaceholder) in all) {
            val part = if (doc == outcome.doc) text else entries[doc]?.joinToString("\n") ?: continue
            for ((placeholder, values) in byPlaceholder) {
                if (placeholder in part) placeholders.give(doc, placeholder, values)
            }
        }
    }

    private fun run(
        client: ApiClient,
        tool: String,
        args: JsonObject,
        replaced: Replaced,
        address: String? = null,
        quiet: Boolean = false,
    ): Outcome {
        tools.firstOrNull { it.name == tool }?.let { unknownArguments(it, args) }
        val snapshot = service.snapshot ?: return unavailable()
        val policies = Policies.of(snapshot) ?: return unavailable()
        val view =
            View(
                snapshot,
                policies,
                Gate(policies, snapshot.folderNotes, client, redaction != null),
                window(client),
                replaced,
                notifier.takeUnless { quiet },
            )
        return when (tool) {
            SEARCH -> search(view, args)
            BROWSE -> browse(view, args)
            RECENT -> recent(view, args)
            GET_METADATA -> metadata(view, args)
            GET_DOCUMENT -> document(view, args)
            REVEAL -> reveal(view, args)
            PLAN_CHANGES -> planChanges(view, args)
            GET_PLAN -> planStatus(view, args)
            VAULT_INFO -> vaultInfo(view)
            ADD_TO_INBOX -> addToInbox(view, args, address)
            else -> Outcome(ToolOutput("Unknown tool: $tool", isError = true), FAILED, error = "unknown tool")
        }
    }

    /**
     * Refuses arguments [spec] does not take, where its schema says `additionalProperties: false`:
     * the protocol layer leaves the arguments to chiro (its own check answers in the server's
     * language), and a misspelt filter should not quietly widen a search.
     */
    private fun unknownArguments(
        spec: ToolSpec,
        args: JsonObject,
    ) {
        if (spec.inputSchema["additionalProperties"] != JsonPrimitive(false)) return
        val known = (spec.inputSchema["properties"] as? JsonObject)?.keys.orEmpty()
        val unknown = args.keys - known
        if (unknown.isEmpty()) return
        val takes = if (known.isEmpty()) "no arguments" else known.joinToString()
        throw BadArguments("${spec.name} takes $takes, not ${unknown.joinToString()}")
    }

    /** One client's view of one snapshot: what the gate decided for every document, worked out once. */
    private class View(
        val snapshot: VaultSnapshot,
        val policies: Policies,
        val gate: Gate,
        /** The client's placeholder window; null without redaction. */
        val placeholders: Placeholders?,
        /** What this answer's redaction replaced, per document. */
        val replaced: Replaced,
        /** Pushes a waiting request or plan to you; null without pushes, or for a caller that shows it itself. */
        val notifier: Notifier? = null,
    ) {
        val decided: List<Pair<Document, Access>> = snapshot.documents.map { it to gate.access(it) }
        val visible: List<Pair<Document, Access>> = decided.filter { it.second.visible }

        /** Every vault folder chiro knows of: those with a folder note and those holding documents. */
        val folders: Set<String> =
            (snapshot.folderNotes.keys + snapshot.documents.flatMap { it.location.chain })
                .filter { Location.of(it).zone == Location.Zone.VAULT }
                .toSortedSet()

        /**
         * The folders the client may browse: those whose folder tier is within its limit, and the
         * folders above them, whose names their paths show anyway. A category may set a more open
         * tier than its area's default, so an area can lead to an Open category.
         */
        val browsable: Set<String> =
            folders.filter { gate.sees(it) }.flatMap { Location(it).chain }.toSortedSet()

        /** The document with [id], the filed one first if a copy sits in the trash. */
        fun byId(id: String): Pair<Document, Access>? {
            val wanted = id.trim().uppercase()
            return decided
                .filter { it.first.meta.id == wanted }
                .minByOrNull { if (it.first.location.zone == Location.Zone.VAULT) 0 else 1 }
        }

        /**
         * [folder] as the client may read it: each level whose folder tier releases redacted text
         * to it with the known secrets in its name replaced. A client finds folders by their
         * Johnny.Decimal codes, which stay.
         */
        fun name(
            folder: String,
            redaction: GatewayRedaction?,
            /** The document whose entry shows the folder; its replacements count as given with it. */
            doc: String? = null,
        ): String {
            if (redaction == null || placeholders == null) return folder
            val levels = folder.split('/')
            return levels.indices.joinToString("/") { i ->
                val path = levels.take(i + 1).joinToString("/")
                if (gate.redactsName(path)) redaction.known(levels[i], placeholders, replaced.into(doc)) else levels[i]
            }
        }

        fun countBelow(folder: String): Int =
            visible.count { (d, _) -> d.location.folder == folder || d.location.folder.startsWith("$folder/") }
    }

    private fun search(
        view: View,
        args: JsonObject,
    ): Outcome {
        val query = args.string("query")?.trim()?.takeIf { it.isNotEmpty() } ?: throw BadArguments("query is required")
        if (query.length > MAX_QUERY) throw BadArguments("query is longer than $MAX_QUERY characters")
        val limit = args.int("limit", 10, 1..25)
        val type = args.string("type")?.trim()
        val tag = args.string("tag")?.trim()?.trimEnd('/')
        val from = args.date("from")
        val to = args.date("to")
        val folder =
            args.string("folder")?.let { wanted ->
                when (val found = resolveFolder(view, wanted)) {
                    is FolderLookup.Found -> found.folder
                    is FolderLookup.Missing -> return noFolder(wanted, found.hidden)
                }
            }
        // Documents that wait for approval are searched by their text too, unless `ask_search: none`
        // keeps them out: a match tells the client a little of what is in them.
        val searchable =
            view.visible.filter { (_, access) ->
                access is Access.Full || (access is Access.NeedsApproval && view.policies.askSearchText)
            }
        val candidates =
            searchable
                .map { it.first }
                .filter { d ->
                    folder == null || d.location.folder == folder || d.location.folder.startsWith("$folder/")
                }.filter { d -> type == null || d.meta.type == type }
                .filter { d -> tag == null || d.meta.tags.any { it == tag || it.startsWith("$tag/") } }
                .filter { d -> from == null || d.meta.date?.isBefore(from) == false }
                .filter { d -> to == null || d.meta.date?.isAfter(to) == false }
        val access = searchable.associate { (d, a) -> d.meta.id!! to a }
        val byId = candidates.associateBy { it.meta.id!! }
        val hits =
            service.index
                .search(query, limit, only = byId.keys)
                .mapNotNull { byId[it.key] }
        val results = hits.map { summary(view, it, access.getValue(it.meta.id!!)) }
        return listed(buildJsonObject { putJsonArray("results") { results.forEach { add(it) } } }, hits)
    }

    private fun browse(
        view: View,
        args: JsonObject,
    ): Outcome {
        val wanted = args.string("folder")?.trim()?.takeIf { it.isNotEmpty() }
        val folder =
            wanted?.let {
                when (val found = resolveFolder(view, it)) {
                    is FolderLookup.Found -> found.folder
                    is FolderLookup.Missing -> return noFolder(it, found.hidden)
                }
            }
        val children =
            view.folders.filter { f ->
                (if (folder == null) !f.contains('/') else f.substringBeforeLast('/', "") == folder) &&
                    f in view.browsable
            }
        val documents =
            if (folder == null) emptyList() else view.visible.filter { (d, _) -> d.location.folder == folder }
        val answer =
            buildJsonObject {
                folder?.let { put("folder", view.name(it, redaction)) }
                putJsonArray("folders") {
                    children.forEach { f ->
                        add(
                            buildJsonObject {
                                put("folder", view.name(f, redaction))
                                put("documents", view.countBelow(f))
                            },
                        )
                    }
                }
                putJsonArray("documents") { documents.forEach { (d, a) -> add(summary(view, d, a)) } }
            }
        return listed(answer, documents.map { it.first })
    }

    /**
     * The archive as far as this client sees it: how many documents it may see and how many
     * of them wait for an approval, the folders it may browse, its documents per tier, their types,
     * languages and dates, the tier it sees up to, whether it may propose changes or add documents, and the
     * versions. Counted over what the gate lets it see, as browse counts; never the inbox, the
     * trash, sizes or anything above its limit, which
     * would tell it that there is more. Its `note` says that absence is not evidence.
     */
    private fun vaultInfo(view: View): Outcome {
        val documents = view.visible
        val levels = view.browsable.groupingBy { Location.of(it).level }.eachCount()
        val tiers = documents.groupingBy { tierOf(it.second) }.eachCount()
        val dates = documents.mapNotNull { it.first.meta.date }
        val answer =
            buildJsonObject {
                put("documents", documents.size)
                put("waiting_for_approval", documents.count { it.second is Access.NeedsApproval })
                putJsonObject("folders") {
                    put("areas", levels["area"] ?: 0)
                    put("categories", levels["category"] ?: 0)
                    put("ids", levels["id"] ?: 0)
                }
                putJsonObject("tiers") {
                    view.policies.tiers
                        .filter { (tiers[it.id] ?: 0) > 0 }
                        .forEach { put(it.id, tiers.getValue(it.id)) }
                }
                putJsonObject("types") {
                    documents
                        .mapNotNull { it.first.meta.type }
                        .groupingBy { it }
                        .eachCount()
                        .entries
                        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                        .forEach { put(it.key, it.value) }
                }
                // The languages of what it reads in full, most frequent first: get_metadata shows each
                // of those, so the count tells it nothing new, and it can search in the archive's words.
                val languages =
                    documents
                        .filter { it.second is Access.Full }
                        .flatMap { (d, _) ->
                            (d.meta.raw["lang"] as? List<*>).orEmpty().map { it.toString() }.distinct()
                        }.groupingBy { it }
                        .eachCount()
                        .entries
                        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                if (languages.isNotEmpty()) putJsonArray("languages") { languages.forEach { add(it.key) } }
                dates.minOrNull()?.let { put("oldest_date", it.toString()) }
                dates.maxOrNull()?.let { put("newest_date", it.toString()) }
                // In words of its own, not the keys of clients.yaml, which no answer names.
                val client = view.gate.client
                putJsonObject("you") {
                    put("sees_up_to", view.gate.limit)
                    put("trust", client.trust.name.lowercase())
                    put("may_propose_changes", PlanTools.writes(client))
                    // add_to_inbox, named without the inbox, of which vault_info says nothing.
                    put("may_add_documents", mayAddToInbox(client))
                }
                put("chiro", chiro.core.BuildInfo.version)
                put("vault_format", chiro.core.service.VaultFacts.FORMAT)
                put("note", GatewayTools.ABSENT_NOTE)
            }
        return Outcome(ToolOutput(JSON.encodeToString(JsonObject.serializer(), answer)), RELEASED)
    }

    private fun recent(
        view: View,
        args: JsonObject,
    ): Outcome {
        val days = args.int("days", 30, 1..366)
        val limit = args.int("limit", 20, 1..50)
        val since = clock.instant().minus(Duration.ofDays(days.toLong()))
        // By when each was filed: `filed`, else `added`; the same time, the newer id first.
        val found =
            view.visible
                .filter { (d, _) -> Filed.at(d.meta)?.isBefore(since) == false }
                .sortedWith(compareBy(Filed.NEWEST_FIRST) { it.first })
                .take(limit)
        val answer =
            buildJsonObject {
                putJsonArray("results") {
                    found.forEach { (d, a) ->
                        // A document that waits for approval shows no times.
                        if (a is Access.Full) {
                            add(JsonObject(summary(view, d, a) + times(d)))
                        } else {
                            add(summary(view, d, a))
                        }
                    }
                }
            }
        return listed(answer, found.map { it.first })
    }

    private fun metadata(
        view: View,
        args: JsonObject,
    ): Outcome {
        val id = args.string("id") ?: throw BadArguments("id is required")
        val (document, access) = view.byId(id) ?: return notFound(id, null)
        if (access is Access.Hidden) return notFound(id, access)
        val tier = tierOf(access)
        val meta = document.meta
        val answer =
            if (access is Access.Full) {
                JsonObject(
                    summary(view, document, access) +
                        buildJsonObject {
                            put("tier", tier)
                            meta.raw["date_source"]?.let { put("date_source", it.toString()) }
                            times(document).forEach { (key, value) -> put(key, value) }
                            (meta.raw["pages"] as? Number)?.let { put("pages", it.toInt()) }
                            (meta.raw["lang"] as? List<*>)?.let { langs ->
                                putJsonArray("lang") { langs.forEach { add(it.toString()) } }
                            }
                            meta.ocr?.let { put("ocr", it) }
                            if (meta.signed) put("signed", true)
                        },
                )
            } else {
                summary(view, document, access)
            }
        val text = JSON.encodeToString(JsonObject.serializer(), answer)
        return Outcome(
            ToolOutput(text),
            if (PlanTools.PLACEHOLDER.containsMatchIn(text)) REDACTED else RELEASED,
            doc = meta.id,
            tier = tier,
        )
    }

    private fun document(
        view: View,
        args: JsonObject,
    ): Outcome {
        val id = args.string("id") ?: throw BadArguments("id is required")
        val pages = args.string("pages")?.let { pageRange(it) }
        val (listed, seen) = view.byId(id) ?: return notFound(id, null)
        if (seen is Access.Hidden) return notFound(id, seen)
        // Decide again from the files as they are now: the snapshot may be a few seconds old.
        val (document, now) = fresh(view, listed)
        val access = stricter(seen, now)
        if (access is Access.Hidden) return notFound(id, access)
        val tier = tierOf(access)
        val client = view.gate.client
        // Without approvals, a document that waits for them gets no further.
        if (access is Access.NeedsApproval &&
            approvals == null
        ) {
            return waiting(view, document, access, tier, null, null)
        }
        val redacted = (access as? Access.Full)?.redacted == true || (access as? Access.NeedsApproval)?.redacted == true
        val redact: ((String) -> String)? =
            if (redacted) {
                { s -> redaction!!.text(s, view.placeholders!!, view.replaced.into(document.meta.id)) }
            } else {
                null
            }
        val part =
            try {
                DocumentText(service.vault).read(document, pages, redact)
            } catch (_: NotAnalysed) {
                return Outcome(
                    ToolOutput(GatewayMessages.NOT_ANALYSED, isError = true),
                    FAILED,
                    doc = document.meta.id,
                    tier = tier,
                    error = "not analysed",
                )
            }
        val shown = if (access is Access.NeedsApproval) Access.Full(tier, redacted) else access
        val header =
            JsonObject(
                summary(view, document, shown) +
                    buildJsonObject {
                        put("tier", tier)
                        part.pages?.let { put("pages", it) }
                        part.nextPages?.let { put("next_pages", it) }
                        if (part.truncated) put("truncated", true)
                    },
            )
        val nonce = HexFormat.of().formatHex(ByteArray(4).also { RANDOM.nextBytes(it) })
        val text =
            buildString {
                append(JSON.encodeToString(JsonObject.serializer(), header)).append("\n\n")
                append(
                    "<<<chiro-document $nonce id=${document.meta.id} tier=$tier${if (redacted) " redacted" else ""}>>>\n",
                )
                append(GatewayMessages.UNTRUSTED).append("\n")
                if (redacted) append(GatewayMessages.REDACTED_NOTE).append("\n")
                append("\n")
                append(part.text.ifBlank { "(This document has no text.)" }).append('\n')
                append("<<<end chiro-document $nonce>>>")
            }
        val released = if (redacted) REDACTED else RELEASED
        // Why it waits: its tier or flags, or the bulk brake, which stops Open documents too.
        val reasons =
            (access as? Access.NeedsApproval)?.reasons
                ?: brake
                    .stops(
                        client.id,
                        view.policies.bulkBrake,
                        document.meta.id!!,
                        text.encodeToByteArray().size.toLong(),
                    )?.let { listOf(it) }
        if (reasons == null) {
            return Outcome(ToolOutput(text), released, doc = document.meta.id, tier = tier, pages = part.pages)
        }
        val approvals =
            approvals
                ?: return waiting(view, document, Access.NeedsApproval(tier, reasons, redacted), tier, null, reasons)
        val doc = document.meta.id!!
        val payloadSha = Tokens.sha256(part.text)
        val flagged = reasons.any { it.startsWith("flag ") }
        val once =
            approvals
                .approvedOnce(
                    client.id,
                    client.tokenSha256,
                    doc,
                    part.pages,
                    payloadSha,
                )?.also { approvals.use(it.id) }
        if (once == null) {
            // Before the hour's grant: an hour you give the client later does not undo a denial.
            approvals.denied(client.id, doc, part.pages, payloadSha)?.let {
                return Outcome(
                    ToolOutput(GatewayMessages.DENIED, isError = true),
                    DENIED,
                    doc = doc,
                    tier = tier,
                    approval = it.id,
                )
            }
        }
        val granted =
            once?.id ?: approvals.hourGrantFor(client.id, client.tokenSha256, doc)?.takeIf { !flagged }?.approval
        if (granted != null) {
            // Asked for before the hour was given, it waits for nothing any more.
            if (once == null) approvals.waiting(client.id, doc, part.pages, payloadSha)?.let { approvals.passed(it.id) }
            return Outcome(
                ToolOutput(text),
                APPROVED,
                doc = doc,
                tier = tier,
                pages = part.pages,
                approval = granted,
                redacted = redacted,
            )
        }
        val request =
            approvals.waiting(client.id, doc, part.pages, payloadSha)
                ?: approvals
                    .create(
                        client.id,
                        client.name,
                        client.tokenSha256,
                        doc,
                        part.pages,
                        tier,
                        reasons,
                        redacted,
                        part.text,
                    ).let { (request, key) ->
                        view.notifier?.approvalWaiting(request, link(request.id, key))
                        request
                    }
        return waiting(view, document, Access.NeedsApproval(tier, reasons, redacted), tier, request, reasons)
    }

    /**
     * Values behind placeholders in clear: only placeholders this client was given for
     * this document within its window, never for a flagged document, only where the document's
     * tier says `reveal: approve`, and always after your approval of exactly these values, once.
     */
    private fun reveal(
        view: View,
        args: JsonObject,
    ): Outcome {
        val id = args.string("id") ?: throw BadArguments("id is required")
        val wanted = args.placeholders()
        val (listed, seen) = view.byId(id) ?: return notFound(id, null)
        if (seen is Access.Hidden) return notFound(id, seen)
        val (document, now) = fresh(view, listed)
        val access = stricter(seen, now)
        if (access is Access.Hidden) return notFound(id, access)
        val tier = tierOf(access)
        val doc = document.meta.id!!
        val client = view.gate.client

        fun refused(
            message: String,
            error: String,
        ) = Outcome(ToolOutput(message, isError = true), FAILED, doc = doc, tier = tier, error = error)

        // In quarantine: what such a document holds is aimed at a machine.
        if (document.meta.flags.isNotEmpty()) return refused(GatewayMessages.REVEAL_FLAGGED, "flagged")
        if (!view.policies.reveals(tier)) return refused(GatewayMessages.REVEAL_OFF.format(tier), "reveal off")
        val redacted = (access as? Access.Full)?.redacted == true || (access as? Access.NeedsApproval)?.redacted == true
        val placeholders = view.placeholders
        if (!redacted || placeholders == null) return refused(GatewayMessages.REVEAL_NOT_REDACTED, "not redacted")
        val values = wanted.associateWith { placeholders.given(doc, it)?.sorted() }
        val missing = values.filterValues { it == null }.keys
        if (missing.isNotEmpty()) {
            return refused(
                GatewayMessages.REVEAL_NOT_GIVEN.format(missing.joinToString()),
                "not given",
            )
        }
        val approvals = approvals ?: return refused(GatewayMessages.REVEAL_NO_APPROVALS, "no approvals")
        val shown = values.mapValues { it.value!! }
        // Exactly what would leave, one value per line, as you approve it.
        val payload =
            shown.entries.joinToString("\n") { (p, vs) ->
                vs.joinToString("\n") { "${JsonPrimitive(p)}: ${JsonPrimitive(it)}" }
            }
        val payloadSha = Tokens.sha256(payload)
        val reasons = listOf("reveal ${wanted.joinToString(" ")}")
        approvals.approvedOnce(client.id, client.tokenSha256, doc, null, payloadSha, ApprovalRequest.REVEAL)?.let {
            approvals.use(it.id)
            val answer =
                buildJsonObject {
                    put("id", doc)
                    putJsonObject("values") {
                        shown.forEach { (p, vs) -> putJsonArray(p) { vs.forEach { v -> add(v) } } }
                    }
                    put("approval", it.id)
                    put("message", GatewayMessages.REVEALED)
                }
            return Outcome(
                ToolOutput(JSON.encodeToString(JsonObject.serializer(), answer)),
                REVEALED,
                doc = doc,
                tier = tier,
                approval = it.id,
            )
        }
        approvals.denied(client.id, doc, null, payloadSha, ApprovalRequest.REVEAL)?.let {
            return Outcome(
                ToolOutput(GatewayMessages.REVEAL_DENIED, isError = true),
                DENIED,
                doc = doc,
                tier = tier,
                approval = it.id,
            )
        }
        val request =
            approvals.waiting(client.id, doc, null, payloadSha, ApprovalRequest.REVEAL)
                ?: run {
                    // The cap: a flood of requests would only teach you to tap approve.
                    val cap = view.policies.bulkBrake.reveals
                    if (approvals.asked(client.id, ApprovalRequest.REVEAL, clock.instant().minus(HOUR)) >= cap) {
                        return Outcome(
                            ToolOutput(GatewayMessages.REVEAL_CAP.format(cap), isError = true),
                            FAILED,
                            doc = doc,
                            tier = tier,
                            error = "reveal cap",
                        )
                    }
                    approvals
                        .create(
                            client.id,
                            client.name,
                            client.tokenSha256,
                            doc,
                            null,
                            tier,
                            reasons,
                            false,
                            payload,
                            ApprovalRequest.REVEAL,
                            wanted,
                            client.trust.name.lowercase(),
                        ).let { (request, key) ->
                            view.notifier?.approvalWaiting(request, link(request.id, key))
                            request
                        }
                }
        val url = link(request.id, null)
        val answer =
            buildJsonObject {
                put("id", doc)
                putJsonArray("placeholders") { wanted.forEach { add(it) } }
                put("approval", request.id)
                put("approval_url", url)
                put("message", GatewayMessages.REVEAL_WAITING)
            }
        return Outcome(
            ToolOutput(
                JSON.encodeToString(JsonObject.serializer(), answer),
                approval = ApprovalPrompt(request.id, url, GatewayMessages.REVEAL_ELICITATION),
            ),
            APPROVAL_REQUIRED,
            doc = doc,
            tier = tier,
            approval = request.id,
            reasons = reasons,
        )
    }

    /** The answer for a document that waits for your approval: its entry, why it waits, and where to approve. */
    private fun waiting(
        view: View,
        document: Document,
        access: Access.NeedsApproval,
        tier: String,
        request: ApprovalRequest?,
        reasons: List<String>?,
    ): Outcome {
        val url = request?.let { link(it.id, null) }
        val message =
            when {
                request == null && reasons?.any { it.startsWith("bulk brake") } == true -> GatewayMessages.BRAKE
                request == null -> GatewayMessages.APPROVAL
                else -> GatewayMessages.WAITING
            }
        val answer =
            JsonObject(
                summary(view, document, access) +
                    buildJsonObject {
                        reasons?.let { r -> putJsonArray("reasons") { r.forEach { add(it) } } }
                        request?.let { put("approval", it.id) }
                        url?.let { put("approval_url", it) }
                        put("message", message)
                    },
            )
        return Outcome(
            ToolOutput(
                JSON.encodeToString(JsonObject.serializer(), answer),
                approval = request?.let { ApprovalPrompt(it.id, url!!, GatewayMessages.ELICITATION) },
            ),
            APPROVAL_REQUIRED,
            doc = document.meta.id,
            tier = tier,
            approval = request?.id,
            reasons = reasons ?: access.reasons,
        )
    }

    /** The approval page for [id]; with the push's [key], the link that opens and decides that one request. */
    private fun link(
        id: String,
        key: String?,
    ): String = (base ?: "") + "/approvals/$id" + (key?.let { "?key=$it" } ?: "")

    /**
     * `add_to_inbox`: a text into the inbox now, or a one-time link to send a file to. What it adds
     * waits there for the owner; the client files nothing. The fields it gives are suggested there,
     * and its folder must be one it may see.
     */
    private fun addToInbox(
        view: View,
        args: JsonObject,
        address: String?,
    ): Outcome {
        val client = view.gate.client
        val inbox = inbox
        if (inbox == null || !client.addToInbox) {
            return Outcome(ToolOutput(ClientInbox.OFF_MESSAGE, isError = true), REFUSED, error = "inbox off")
        }
        val title = args.string("title")
        val text = args.string("text")
        val name = args.string("name")
        val size =
            when (val value = args["size"]) {
                null, JsonNull -> null
                is JsonPrimitive ->
                    value.content.toLongOrNull()
                        ?: throw BadArguments("size must be a whole number of bytes")
                else -> throw BadArguments("size must be a whole number of bytes")
            }
        val textForm = name == null && size == null
        if (if (textForm) title == null && text == null else text != null || name == null) {
            throw BadArguments("give title and text to add a text, or name (and size) to send a file; not both")
        }
        val folder =
            args.string("folder")?.takeIf { it.isNotBlank() }?.let { wanted ->
                when (val found = resolveFolder(view, wanted)) {
                    is FolderLookup.Found ->
                        found.folder.takeIf { Location.of(it).id != null }
                            ?: throw BadArguments(
                                "folder must be an ID folder, such as 12.02, not an area or a category",
                            )
                    is FolderLookup.Missing -> return noFolder(wanted, found.hidden)
                }
            }
        val fields =
            SuggestedFields(
                type = args.string("type"),
                title = title,
                correspondent = args.string("correspondent"),
                tags = args.strings("tags"),
                folder = folder,
                date = args.date("date"),
            )
        // Of a text, the log keeps its title, size and hash: the text itself is in the archive, or was refused.
        val logged =
            if (textForm) {
                buildJsonObject {
                    title?.let { put("title", it.take(ClientInbox.MAX_TITLE)) }
                    text?.let {
                        put("text_length", it.length)
                        put("text_sha256", Tokens.sha256(it))
                    }
                    for (key in FIELDS) args[key]?.let { put(key, it) }
                }
            } else {
                null
            }
        return try {
            if (textForm) {
                if (title.isNullOrBlank() ||
                    text.isNullOrBlank()
                ) {
                    throw BadArguments("a text needs both title and text")
                }
                val added = inbox.addText(client, title, text, fields)
                Outcome(
                    ToolOutput(inboxAnswer(added.id, title.trim(), inbox.left(client))),
                    ADDED,
                    doc = added.id,
                    args = logged,
                )
            } else {
                val where =
                    base ?: address?.trimEnd('/')
                        ?: return Outcome(
                            ToolOutput(GatewayMessages.NO_ADDRESS, isError = true),
                            FAILED,
                            error = "no address",
                        )
                val given = inbox.link(client, name!!, size, fields)
                val url = "$where/upload/${given.token}"
                val answer =
                    buildJsonObject {
                        put("upload_url", url)
                        put("method", "PUT")
                        put("command", "curl --fail-with-body -T ${shellQuoted(given.name)} ${shellQuoted(url)}")
                        put("name", given.name)
                        put("expires", given.expires.toString())
                        put("message", GatewayMessages.LINK.format(inbox.linkLife.toMinutes()))
                    }
                Outcome(ToolOutput(JSON.encodeToString(JsonObject.serializer(), answer)), LINK)
            }
        } catch (e: ClientInbox.Refused) {
            Outcome(ToolOutput(e.message!!, isError = true), REFUSED, error = e.reason, args = logged)
        }
    }

    /**
     * What a client is told of a document it added: its id and its own words. Not where chiro
     * suggests filing it, nor the name chiro gave it, which can name folders and correspondents
     * beyond the client's limit.
     */
    private fun inboxAnswer(
        id: String?,
        title: String,
        left: Int,
    ): String =
        JSON.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                id?.let { put("id", it) }
                put("title", title)
                put("status", "inbox")
                put("message", "In the inbox. ${GatewayMessages.ADDED}")
                put("left_today", left.coerceAtLeast(0))
                if (id != null) base?.let { put("link", "$it/documents/$id") }
            },
        )

    /**
     * A plan the client proposes: checked here for what only the gateway knows (what
     * the client can see, whether it can read a note in full), then by the plan engine for
     * policy. It waits for you; the client learns its id, never chiro's rendering of it.
     */
    private fun planChanges(
        view: View,
        args: JsonObject,
    ): Outcome {
        val client = view.gate.client
        if (!PlanTools.writes(client)) {
            return Outcome(ToolOutput(GatewayMessages.NO_WRITES, isError = true), FAILED, error = "write_mode none")
        }
        val ops =
            try {
                PlanTools.parse(args)
            } catch (e: PlanTools.Invalid) {
                throw BadArguments(e.message!!)
            }
        val unseen = mutableMapOf<String, String>()
        val resolved =
            ops.mapIndexed { i, op ->
                val n = i + 1
                when (op) {
                    is CreateNote ->
                        when (val found = resolveFolder(view, op.folder)) {
                            is FolderLookup.Found -> op.copy(folder = found.folder)
                            is FolderLookup.Missing -> return noFolder(op.folder, found.hidden)
                        }
                    else -> {
                        val (document, access) = view.byId(op.target!!) ?: return notFound(op.target!!, null)
                        if (access is Access.Hidden) return notFound(op.target!!, access)
                        val id = document.meta.id!!
                        if (access !is Access.Full || access.redacted) unseen[document.fileName] = "document $id"
                        when (op) {
                            is EditNote -> {
                                if (access !is Access.Full || access.redacted) {
                                    throw BadArguments("operation $n: you can edit only notes you can read in full")
                                }
                                op.copy(doc = id)
                            }
                            is Move ->
                                when (val found = resolveFolder(view, op.to)) {
                                    is FolderLookup.Found -> op.copy(doc = id, to = found.folder)
                                    is FolderLookup.Missing -> return noFolder(op.to, found.hidden)
                                }
                            is SetMetadata -> op.copy(doc = id)
                            is Rename -> op.copy(doc = id)
                            is Trash -> op.copy(doc = id)
                            else -> throw BadArguments("operation $n is not a client's to propose")
                        }
                    }
                }
            }
        val (plan, reused) =
            try {
                service.proposal(resolved, client.by)
            } catch (e: PlanRejected) {
                // The engine's reasons name files; a client learns no name it could not read.
                val reasons = e.reasons.map { r -> unseen.entries.fold(r) { acc, (name, id) -> acc.replace(name, id) } }
                return Outcome(
                    ToolOutput("chiro refuses this plan:\n" + reasons.joinToString("\n") { "- $it" }, isError = true),
                    FAILED,
                    error = "plan rejected",
                )
            }
        // The same plan again: the owner heard of it when it was made.
        if (!reused) view.notifier?.planProposed(plan, client.name)
        val answer =
            buildJsonObject {
                put("plan", plan.id)
                put("status", "pending")
                put("operations", resolved.size)
                put("message", GatewayMessages.PLAN)
            }
        return Outcome(ToolOutput(JSON.encodeToString(JsonObject.serializer(), answer)), PROPOSED, plan = plan.id)
    }

    /** Where one of the client's own plans stands; another client's plan is as unknown as none. */
    private fun planStatus(
        view: View,
        args: JsonObject,
    ): Outcome {
        val id = args.string("plan")?.trim()?.uppercase() ?: throw BadArguments("plan is required")
        val known = service.planStatus(id)?.takeIf { it.first == view.gate.client.by }
        val answer =
            buildJsonObject {
                put("plan", id)
                put("status", known?.second ?: "gone")
                if (known == null) put("message", GatewayMessages.PLAN_GONE)
            }
        return Outcome(ToolOutput(JSON.encodeToString(JsonObject.serializer(), answer)), RELEASED, plan = id)
    }

    /**
     * [document] with its notes file and the folder notes above it read from disk now, and what
     * the gate decides from them and the current policies.yaml. A folder note that cannot be read
     * keeps what the snapshot had; a document whose files are gone is hidden.
     */
    private fun fresh(
        view: View,
        document: Document,
    ): Pair<Document, Access> {
        val root = service.vault
        val notesPath = document.notesPath ?: return document to Access.Hidden(null)
        val notesFile = root.resolve(notesPath)
        if (!notesFile.exists() || !root.resolve(document.path).exists()) return document to Access.Hidden(null)
        val data =
            runCatching { Frontmatter.parse(notesFile.readText())?.data }.getOrNull()
                ?: return document to Access.Hidden(null)
        val current = document.copy(meta = NotesMeta(data))
        if (current.meta.id != document.meta.id) return document to Access.Hidden(null)
        val notes = view.snapshot.folderNotes.toMutableMap()
        for (folder in document.location.chain) {
            // A note left under the folder's earlier name still counts, only tightening.
            val lostName = view.snapshot.folderNotes[folder]?.lostName
            val note =
                listOfNotNull(FolderNote(folder, emptyMap()), lostName?.let { FolderNote(folder, emptyMap(), it) })
                    .firstOrNull { root.resolve(it.path).exists() }
            if (note == null) {
                notes.remove(folder)
                continue
            }
            runCatching { Frontmatter.parse(root.resolve(note.path).readText()) }.getOrNull()?.let {
                notes[folder] = note.copy(raw = it.data)
            }
        }
        val policies = Policies.of(view.snapshot) ?: return document to Access.Hidden(null)
        return current to Gate(policies, notes, view.gate.client, redaction != null).access(current)
    }

    private sealed interface FolderLookup {
        data class Found(
            val folder: String,
        ) : FolderLookup

        data class Missing(
            val hidden: Boolean,
        ) : FolderLookup
    }

    /** A folder by its path or by its Johnny.Decimal code (`10-19`, `12`, `12.02`). */
    private fun resolveFolder(
        view: View,
        wanted: String,
    ): FolderLookup {
        val clean = wanted.trim().trimEnd('/')
        val match =
            view.folders.firstOrNull { it == clean }
                ?: view.folders
                    .filter { f -> f.substringAfterLast('/').let { it == clean || it.startsWith("$clean ") } }
                    .singleOrNull()
                ?: return FolderLookup.Missing(hidden = false)
        return if (match in view.browsable) FolderLookup.Found(match) else FolderLookup.Missing(hidden = true)
    }

    private fun summary(
        view: View,
        document: Document,
        access: Access,
    ): JsonObject {
        val meta = document.meta
        return buildJsonObject {
            put("id", meta.id)
            when (access) {
                is Access.Full -> describe(view, document, access.redacted, ListedMetadata.FULL)
                else -> {
                    // A document that waits: as much as ask_search_metadata says, and
                    // only id, type, date and folder of one whose content aims at a model.
                    val level =
                        if (Flags.INJECTION_SUSPECT in
                            meta.flags
                        ) {
                            ListedMetadata.MINIMAL
                        } else {
                            view.policies.askSearchMetadata
                        }
                    describe(view, document, (access as? Access.NeedsApproval)?.redacted == true, level)
                    put("requires_approval", true)
                }
            }
            // Where the owner reads it in the web app, signed in with a passkey: the same for every
            // client, and nothing a client could open without that sign-in.
            base?.let { put("link", "$it/documents/${meta.id}") }
        }
    }

    /**
     * Id, type, date and folder always; with [level] TITLE the title, with FULL what a readable
     * document shows. [redacted]: title, correspondent and file name as the detector and the
     * known-secrets list leave them, tags and folder names as the list leaves them, or no title,
     * correspondent and file name at all while the detector has not analysed them yet.
     */
    private fun kotlinx.serialization.json.JsonObjectBuilder.describe(
        view: View,
        document: Document,
        redacted: Boolean,
        level: ListedMetadata,
    ) {
        val meta = document.meta
        val replaced = view.replaced.into(meta.id)
        val fields =
            when {
                level == ListedMetadata.MINIMAL -> null
                redacted -> redaction!!.metadata(document, view.placeholders!!, replaced)
                else -> GatewayRedaction.fieldsOf(document)
            }
        fields?.let { put("title", it.title) }
        meta.date?.let { put("date", it.toString()) }
        if (level == ListedMetadata.FULL) fields?.correspondent?.let { put("correspondent", it) }
        meta.type?.let { put("type", it) }
        if (level == ListedMetadata.FULL) {
            val tags =
                if (redacted) {
                    meta.tags.map {
                        redaction!!.known(
                            it,
                            view.placeholders!!,
                            replaced,
                        )
                    }
                } else {
                    meta.tags
                }
            if (tags.isNotEmpty()) putJsonArray("tags") { tags.forEach { add(it) } }
        }
        // Its folder at every level, named as browse names it: a document the client
        // sees is never looser than its folder, so browse lists it there anyway. The check only
        // keeps that true should the gate ever decide otherwise.
        document.location.folder
            .takeIf { it in view.browsable }
            ?.let { put("folder", view.name(it, redaction, meta.id)) }
        if (level == ListedMetadata.FULL) fields?.let { put("file", it.file) }
        if (level != ListedMetadata.MINIMAL) {
            if (redacted) put("redacted", true)
            if (fields == null) put("redaction_pending", true)
        }
    }

    /**
     * A list's answer. When redaction replaced anything in it (a title, a tag, a folder's name), it
     * is not the vault's own text: `redacted`, and kept in `audit/released/` like a redacted text.
     */
    private fun listed(
        answer: JsonObject,
        documents: List<Document>,
    ): Outcome {
        val text = JSON.encodeToString(JsonObject.serializer(), answer)
        return Outcome(
            ToolOutput(text),
            if (PlanTools.PLACEHOLDER.containsMatchIn(text)) REDACTED else RELEASED,
            docs = documents.mapNotNull { it.meta.id },
        )
    }

    /** The answer for an id the client may not see, byte for byte the answer for an id that does not exist. */
    private fun notFound(
        id: String,
        hidden: Access.Hidden?,
    ) = Outcome(
        ToolOutput("No document with id \"${id.trim()}\" among those you may see.", isError = true),
        if (hidden != null) HIDDEN else FAILED,
        doc = if (hidden != null) id.trim().uppercase() else null,
        tier = hidden?.tier,
        error = if (hidden != null) null else "not found",
    )

    private fun noFolder(
        wanted: String,
        hidden: Boolean,
    ) = Outcome(
        ToolOutput("No folder \"${wanted.trim()}\" among those you may see.", isError = true),
        if (hidden) HIDDEN else FAILED,
        error = if (hidden) null else "not found",
    )

    private fun unavailable() =
        Outcome(
            ToolOutput("The archive is not ready yet; try again in a minute.", isError = true),
            FAILED,
            error = "not ready",
        )

    private fun audit(
        client: ApiClient,
        request: String,
        tool: String,
        outcome: Outcome,
        args: JsonObject,
    ) {
        val log = service.audit() ?: throw IllegalStateException("no audit log")
        val released = outcome.decision in setOf(RELEASED, REDACTED, APPROVED, APPROVAL_REQUIRED, REVEALED)
        // What a cloud client got redacted differs from the vault's text: it is kept, like the
        // classifier's calls, so you can read exactly what left. So are values revealed
        // in clear: the log then names every value that left.
        if (outcome.decision == REDACTED || outcome.decision == REVEALED || outcome.redacted) {
            log.release(request, outcome.output.text)
        }
        log.append(
            AuditRecord(
                by = client.by,
                request = request,
                tool = tool,
                decision = outcome.decision,
                doc = outcome.doc,
                tier = outcome.tier,
                releasedSha256 = if (released) Tokens.sha256(outcome.output.text) else null,
                args = outcome.args ?: capped(args),
                docs = outcome.docs,
                results = outcome.docs?.size,
                pages = outcome.pages,
                error = outcome.error,
                approval = outcome.approval,
                reasons = outcome.reasons,
                plan = outcome.plan,
            ),
        )
    }

    private class Outcome(
        val output: ToolOutput,
        val decision: String,
        val doc: String? = null,
        val tier: String? = null,
        val docs: List<String>? = null,
        val pages: String? = null,
        val error: String? = null,
        val approval: String? = null,
        val reasons: List<String>? = null,
        /** An approved release that went out redacted: its answer is kept like a redacted one. */
        val redacted: Boolean = false,
        val plan: String? = null,
        /** What the log keeps of the arguments, when not the arguments as given. */
        val args: JsonObject? = null,
    )

    companion object {
        const val SEARCH = "search"
        const val BROWSE = "browse"
        const val RECENT = "recent"
        const val GET_METADATA = "get_metadata"
        const val GET_DOCUMENT = "get_document"
        const val PLAN_CHANGES = "plan_changes"
        const val GET_PLAN = "get_plan"
        const val VAULT_INFO = "vault_info"
        const val REVEAL = "reveal"
        const val ADD_TO_INBOX = "add_to_inbox"

        /** What `add_to_inbox` takes about a document beside its title; the log of a text keeps them. */
        private val FIELDS = listOf("folder", "date", "correspondent", "type", "tags")
        const val PROPOSED = "proposed"

        /** A document a client added to the inbox. */
        const val ADDED = ClientInbox.ADDED

        /** An upload link given to a client. */
        const val LINK = "link"

        /** Nothing taken: the client's switch is off, its daily cap is reached, or chiro does not take the file. */
        const val REFUSED = "refused"

        const val RELEASED = "released"
        const val REDACTED = "redacted"
        const val APPROVED = "approved"

        /** Values behind placeholders released in clear after your approval. */
        const val REVEALED = "revealed"
        const val DENIED = "denied"
        const val APPROVAL_REQUIRED = "approval_required"
        const val HIDDEN = "hidden"
        const val FAILED = "failed"

        private const val MAX_QUERY = 500
        private const val MAX_ARGS = 4096

        private val HOUR: Duration = Duration.ofHours(1)
        private val RANDOM = SecureRandom()
        private val JSON = Json { explicitNulls = false }
        private val log = System.getLogger("chiro.mcp")

        private fun tierOf(access: Access): String =
            when (access) {
                is Access.Full -> access.tier
                is Access.NeedsApproval -> access.tier
                is Access.Hidden -> access.tier ?: ""
            }

        /** The stricter of two decisions: hidden over approval over full, and redacted over not. */
        private fun stricter(
            a: Access,
            b: Access,
        ): Access {
            val redacted =
                (a as? Access.Full)?.redacted == true ||
                    (b as? Access.Full)?.redacted == true ||
                    (a as? Access.NeedsApproval)?.redacted == true ||
                    (b as? Access.NeedsApproval)?.redacted == true
            return when {
                a is Access.Hidden -> a
                b is Access.Hidden -> b
                a is Access.NeedsApproval -> a.copy(redacted = redacted)
                b is Access.NeedsApproval -> b.copy(redacted = redacted)
                b is Access.Full -> b.copy(redacted = redacted)
                else -> b
            }
        }

        /**
         * When a document came to chiro (`added`) and when it was filed (`filed`: its own
         * `filed`, else `added`), as instants; only for a document the client reads in full.
         */
        private fun times(document: Document): Map<String, JsonPrimitive> =
            buildMap {
                Filed.added(document.meta)?.let { put("added", JsonPrimitive(it.toString())) }
                Filed.at(document.meta)?.let { put("filed", JsonPrimitive(it.toString())) }
            }

        /** [value] in single quotes for a POSIX shell. */
        private fun shellQuoted(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /** The arguments as given, unless they are too long to keep forever: then their size and hash. */
        private fun capped(args: JsonObject): JsonObject {
            val text = JSON.encodeToString(JsonObject.serializer(), args)
            if (text.length <= MAX_ARGS) return args
            return buildJsonObject {
                put("truncated", true)
                put("length", text.length)
                put("sha256", Tokens.sha256(text))
            }
        }

        /** Every object in [element] that names a document by its id. */
        private fun entriesOf(element: kotlinx.serialization.json.JsonElement): List<JsonObject> =
            when (element) {
                is JsonObject -> listOfNotNull(element.takeIf { "id" in it }) + element.values.flatMap { entriesOf(it) }
                is JsonArray -> element.flatMap { entriesOf(it) }
                else -> emptyList()
            }
    }
}
