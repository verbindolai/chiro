package chiro.core.intake

import chiro.core.classify.ClassifierStep
import chiro.core.classify.CloudClassifier
import chiro.core.filing.FilingRules
import chiro.core.filing.Looks
import chiro.core.journal.JournalEvent
import chiro.core.ocr.OcrText
import chiro.core.plan.Op
import chiro.core.plan.PlanRejected
import chiro.core.plan.SetMetadata
import chiro.core.policy.Policies
import chiro.core.service.VaultService
import chiro.core.text.TextExtractor
import chiro.core.util.DurableFile
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * The cloud classifier's review of new inbox documents on the server, in the background: an upload
 * or a new file is in the inbox at once with the rules' suggestion, and the classifier's follows.
 * Documents that come in while a call is under way go out together in the next one. A scan waits
 * until OCR has read it or given up ([ocrWaits]), so it is sent once, with its text.
 *
 * Which documents wait is kept in `.chiro/reviews.json`, so a restart forgets none. A call that
 * did not get through is made again after each of [retries]; then the rules' suggestion stays, as
 * it does at once when the provider refuses the call.
 */
class ReviewWorker(
    private val service: VaultService,
    private val classifier: () -> CloudClassifier?,
    /** The inbox documents OCR has yet to read, by id. */
    private val ocrWaits: () -> Set<String> = { emptySet() },
    private val onEvents: (List<JournalEvent>) -> Unit = {},
    private val retries: List<Duration> = RETRIES,
    /** How long a pass waits for more files that come in with the first. */
    private val gather: Duration = Duration.ofMillis(500),
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    private val logger = System.getLogger("chiro.classifier")
    private val executor =
        Executors.newSingleThreadScheduledExecutor {
            Thread(it, "chiro-reviews").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val waiting = AtomicBoolean(false)

    @Volatile
    private var closed = false
    private val file: Path = service.vault.resolve(FILE)

    /** The documents that wait, by id, with how often a call for them did not get through. */
    private val queue: MutableMap<String, Int> = load()

    /** When a document whose call did not get through is due again; not kept: a restart tries at once. */
    private val due = mutableMapOf<String, Instant>()

    /** Whether new documents get a review: the classifier is on and can be called. */
    val active: Boolean get() = classifier() != null

    /** The documents whose first review is still to come, by id: after a failed call the rules' suggestion counts. */
    val pending: Set<String>
        get() = synchronized(queue) { queue.filterValues { it == 0 }.keys.toSet() }

    /** Has the inbox documents [ids] reviewed; does nothing while the classifier is off. */
    fun add(ids: Collection<String>) {
        if (ids.isEmpty() || !active) return
        change { ids.forEach { putIfAbsent(it, 0) } }
        wake()
    }

    /** Looks for documents that are ready, soon: after OCR has read one, and after every sync. */
    fun wake() {
        if (synchronized(queue) { queue.isEmpty() }) return
        if (!waiting.compareAndSet(false, true)) return
        schedule(gather) {
            waiting.set(false)
            pass()
        }
    }

    private fun schedule(
        after: Duration,
        block: () -> Unit,
    ) {
        try {
            executor.schedule(block, after.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    /** Reviews what is ready, [TOGETHER] documents a call; for tests, on the caller's thread. */
    fun pass() {
        try {
            while (!closed && !Thread.currentThread().isInterrupted) {
                val ready = ready().take(TOGETHER)
                if (ready.isEmpty()) return
                val again = mutableSetOf<String>()
                try {
                    review(ready, again)
                } catch (e: Exception) {
                    // Counted as a call that did not get through, so no document is tried for ever.
                    again += ready.map { it.meta.id!! }
                    logger.log(System.Logger.Level.ERROR, "the review of ${ready.size} inbox document(s) failed", e)
                }
                // Cut short by the server's end: they are still in the queue, and next in line after the start.
                if (closed || Thread.currentThread().isInterrupted) return
                done(ready.map { it.meta.id!! }, again)
            }
        } catch (e: Exception) {
            logger.log(System.Logger.Level.ERROR, "the inbox reviews stopped", e)
        }
    }

    /** The documents to send now; those filed, trashed or gone meanwhile leave the queue. */
    private fun ready(): List<Document> {
        val snapshot = service.snapshot ?: return emptyList()
        val ids = synchronized(queue) { queue.keys.toList() }
        if (ids.isEmpty()) return emptyList()
        if (classifier() == null) {
            change { clear() }
            return emptyList()
        }
        val documents = ids.mapNotNull { id -> snapshot.document(id)?.takeIf { inInbox(it) } }
        val there = documents.map { it.meta.id!! }.toSet()
        if (there.size < ids.size) change { keys.removeAll(ids.toSet() - there) }
        val unread = ocrWaits()
        val now = clock.instant()
        return documents.filter { d ->
            val id = d.meta.id!!
            id !in unread && synchronized(queue) { due[id] }?.isAfter(now) != true
        }
    }

    private fun inInbox(document: Document) =
        document.location.zone == Location.Zone.INBOX && document.meta.status == "inbox"

    /** One call for [documents]; the ids whose call did not get through go into [again]. */
    private fun review(
        documents: List<Document>,
        again: MutableSet<String>,
    ) {
        val classifier = classifier() ?: return
        val snapshot = service.snapshot!!
        val extractor = TextExtractor(service.vault)
        val suggester = Suggester(Suggester.folders(snapshot), service.examples.of(snapshot))
        // The owner's rules again: one made since the document came in may keep it on the server.
        val rules = FilingRules.of(snapshot)
        val folders = Suggester.folders(snapshot)
        val cases =
            documents.map { d ->
                val text = text(extractor, d)
                val stored = Inbox.suggestion(d.meta)
                // Where a client gave fields, the notes hold them mixed in: chiro's own say what may go out.
                val own = if (stored.client == null) stored else suggester.suggest(text, d.fileName)
                val ruled = rules.apply(own, Looks(d.fileName, text, d.meta.source), folders)
                ClassifierStep.Case(
                    d.meta.id!!,
                    d.fileName,
                    text,
                    ruled.suggestion,
                    doc = d.meta.id,
                    client = stored.client,
                    local = ruled.staysLocal,
                )
            }
        val policies = Policies.of(snapshot)
        val changed = Inbox(service, classifier).review(snapshot, suggester, cases) { again += it }
        // As they are now: one may have been filed while the classifier read it.
        val ops =
            changed.mapNotNull { (id, s) ->
                service.snapshot?.document(id)?.takeIf { inInbox(it) }?.let {
                    val client = Inbox.suggestion(it.meta).client
                    val set = Inbox.toMetadata(s.givenBy(client, it.meta.source, policies))
                    SetMetadata(id, set = set, unset = NotesMeta.SUGGESTION_KEYS.filter { it !in set })
                }
            }
        if (ops.isEmpty()) return
        try {
            onEvents(apply(ops))
        } catch (e: PlanRejected) {
            if (ops.size == 1) throw e
            // One of them was filed in between: the others get their suggestions all the same.
            ops.forEach { op ->
                try {
                    onEvents(apply(listOf(op)))
                } catch (e: PlanRejected) {
                    logger.log(System.Logger.Level.INFO, "a suggestion was not written: ${e.message}")
                }
            }
        }
    }

    /** What intake or OCR read in [document]'s file: without its notes, which are the owner's, and their headings. */
    private fun text(
        extractor: TextExtractor,
        document: Document,
    ): String {
        val own = extractor.extract(document.copy(notesPath = null))
        val read =
            document.notesPath?.takeIf { document.kind == Document.Kind.FILE }?.let { notes ->
                Frontmatter.parse(service.vault.resolve(notes).readText())?.body?.let { OcrText.of(it) }
            }
        return listOfNotNull(own, read).joinToString("\n").trim()
    }

    private fun apply(ops: List<Op>): List<JournalEvent> {
        val plan = service.propose(ops, by = "chiro")
        try {
            return service.apply(plan.id)
        } catch (e: Exception) {
            service.reject(plan.id)
            throw e
        }
    }

    /** Takes [ids] off the queue, except those to try [again], until their retries are used up. */
    private fun done(
        ids: List<String>,
        again: Set<String>,
    ) {
        var next: Duration? = null
        change {
            for (id in ids) {
                val failed = (get(id) ?: 0) + 1
                val wait = if (id in again) retries.getOrNull(failed - 1) else null
                if (wait == null) {
                    remove(id)
                    due.remove(id)
                } else {
                    put(id, failed)
                    due[id] = clock.instant().plus(wait)
                    next = minOf(next ?: wait, wait)
                }
            }
        }
        next?.let { schedule(it) { pass() } }
    }

    private fun load(): MutableMap<String, Int> =
        runCatching { json.decodeFromString(Stored.serializer(), file.readText()).documents.toMutableMap() }
            .getOrElse { mutableMapOf() }

    /** Changes the queue and keeps it; a queue that cannot be written still holds until a restart. */
    private fun change(block: MutableMap<String, Int>.() -> Unit) =
        synchronized(queue) {
            val before = queue.toMap()
            queue.block()
            if (queue == before) return
            runCatching { DurableFile.replace(file, json.encodeToString(Stored.serializer(), Stored(queue))) }
                .onFailure {
                    if (file.parent.exists()) {
                        logger.log(System.Logger.Level.WARNING, "$FILE was not written: ${it.message}")
                    }
                }
            Unit
        }

    override fun close() {
        closed = true
        executor.shutdownNow()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }

    @Serializable
    private data class Stored(
        val documents: Map<String, Int> = emptyMap(),
    )

    companion object {
        /** Where the queue is kept, in the vault. */
        const val FILE = ".chiro/reviews.json"

        /** At most this many documents in one call: more would keep the first of them waiting too long. */
        const val TOGETHER = 20

        /** How long after each call that did not get through the next one is made. */
        val RETRIES: List<Duration> = listOf(1L, 5L, 15L, 60L).map { Duration.ofMinutes(it) }

        private val json = Json { ignoreUnknownKeys = true }
    }
}
