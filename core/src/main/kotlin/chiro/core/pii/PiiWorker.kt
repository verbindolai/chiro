package chiro.core.pii

import chiro.core.clients.Trust
import chiro.core.gateway.DocumentText
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PII detection at ingest, in the background: every filed document whose tier
 * releases redacted text to cloud clients (Redacted, Ask) is analysed once per version of its
 * text, newest first, and the result kept in [PiiStore]. Until then such a document's text is not
 * released to a cloud client. One text at a time, on a thread of its own at low priority, like
 * OCR; [wake] after every sync. When the service cannot answer, it tries again a minute later.
 */
class PiiWorker(
    private val service: VaultService,
    private val detector: PiiDetector,
    private val store: PiiStore = PiiStore.of(service.vault),
    private val log: (String) -> Unit = {},
    private val retryMinutes: Long = 1,
    private val analysed: AnalysedTexts = AnalysedTexts.of(service.vault),
) : AutoCloseable {
    private val executor =
        Executors.newSingleThreadScheduledExecutor {
            Thread(it, "chiro-pii").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val waiting = AtomicBoolean(false)

    /** The detector's version as last heard from it; null until then. Releases need an analysis by it. */
    @Volatile
    var version: String? = null
        private set

    /** `ready`, `analysing 12/54`, `queued` or `waiting: …`, for /api/status. */
    @Volatile
    var status: String = "queued"
        private set

    /**
     * How many of the documents that need an analysis have one, of how many, as the last pass left
     * it or the current one goes; null before the first pass.
     */
    @Volatile
    var coverage: Pair<Int, Int>? = null
        private set

    fun wake() {
        if (!waiting.compareAndSet(false, true)) return
        try {
            executor.execute {
                waiting.set(false)
                pass()
            }
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    /** One pass over everything that needs an analysis; for tests, on the caller's thread. */
    fun pass() {
        try {
            run()
        } catch (e: PiiUnavailable) {
            if (!status.startsWith(
                    "waiting",
                )
            ) {
                log("PII detection: waiting, ${e.message}; trying again every $retryMinutes min")
            }
            status = "waiting: ${e.message}"
            retry()
        } catch (e: Exception) {
            status = "waiting: ${e.javaClass.simpleName}"
            log("PII detection: pass failed (${e.javaClass.simpleName}: ${e.message})")
            retry()
        }
    }

    private fun retry() {
        try {
            executor.schedule({ wake() }, retryMinutes, TimeUnit.MINUTES)
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun run() {
        val snapshot = service.snapshot ?: return
        val policies = Policies.of(snapshot) ?: return
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val documents = needsDetection(snapshot.documents, policies, resolver)
        val version = detector.version().also { this.version = it }
        val text = DocumentText(snapshot.root)
        // Every piece the gateway releases: the pages and notes body, and the title, correspondent
        // and file name, one per line (GatewayRedaction.Fields). Null when the document cannot be read.
        val segments = { d: Document -> runCatching { text.segments(d) }.getOrNull() }
        val contentOf = { d: Document -> CheckedKeys.key(text, d, GatewayRedaction.fieldsOf(d).joined()) }
        val entryOf = { d: Document, texts: List<String> ->
            val tier = resolver.resolve(d).effective
            contentOf(d)?.let { content ->
                val key =
                    PiiStore.sha256(
                        listOf(content, version, tier, Trust.CLOUD.release(policies, tier).name).joinToString("\n"),
                    )
                AnalysedTexts.Entry(key, content, texts.mapTo(mutableSetOf(), PiiStore::sha256))
            }
        }
        val stored = store.hashes()
        // The texts the documents have now. Without all of them, nothing is cleaned up.
        val needed = mutableSetOf<String>()
        var complete = true
        val todo =
            documents.filter { d ->
                // Analysed before with the same file, notes body, fields, tier and detector, and
                // every analysis is still there: not read.
                val before = analysed.get(d.meta.id!!)
                if (before != null && before.key == entryOf(d, emptyList())?.key && stored.containsAll(before.texts)) {
                    needed += before.texts
                    return@filter false
                }
                val read = segments(d)
                if (read == null) complete = false
                val texts = (read.orEmpty() + GatewayRedaction.fieldsOf(d).joined()).filter { it.isNotBlank() }
                texts.mapTo(needed, PiiStore::sha256)
                val missing = texts.any { store.get(it, version) == null }
                if (!missing && read != null) entryOf(d, texts)?.let { analysed.put(d.meta.id!!, it) }
                missing
            }
        coverage = documents.size - todo.size to documents.size
        if (todo.isEmpty()) {
            if (complete) cleanUp(snapshot.documents, documents, needed, contentOf)
            if (status != "ready") log("PII detection: ready, ${documents.size} document(s) analysed ($version)")
            status = "ready"
            return
        }
        log("PII detection: ${todo.size} of ${documents.size} document(s) to analyse ($version)")
        val started = System.nanoTime()
        var pages = 0
        for ((n, d) in todo.withIndex()) {
            if (Thread.currentThread().isInterrupted) return
            status = "analysing ${n + 1}/${todo.size}"
            val read = segments(d)
            if (read == null) complete = false
            val texts = (read.orEmpty() + GatewayRedaction.fieldsOf(d).joined()).filter { it.isNotBlank() }
            texts.mapTo(needed, PiiStore::sha256)
            for (segment in texts) {
                if (store.get(segment, version) != null) continue
                store.put(segment, detector.analyze(segment))
                pages++
            }
            if (read != null) entryOf(d, texts)?.let { analysed.put(d.meta.id!!, it) }
            coverage = documents.size - todo.size + n + 1 to documents.size
        }
        if (complete) cleanUp(snapshot.documents, documents, needed, contentOf)
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        log("PII detection: ready, analysed $pages text(s) of ${todo.size} document(s) in $seconds s")
        status = "ready"
    }

    /**
     * Deletes the analyses of texts no document has any more, and the entries of documents that
     * are gone. [needed] are the texts of the [analysedNow] documents. A document that needs no analysis
     * at the moment, since its tier changed, keeps what it has while its content is the same: the
     * tier may change back, and an analysis takes long. An encrypted one keeps nothing.
     */
    private fun cleanUp(
        all: List<Document>,
        analysedNow: List<Document>,
        needed: Set<String>,
        contentOf: (Document) -> String?,
    ) {
        val current = analysedNow.mapNotNullTo(mutableSetOf()) { it.meta.id }
        val others = all.filter { !it.encrypted && it.meta.id != null }.associateBy { it.meta.id!! }
        val keep = needed.toMutableSet()
        for (id in analysed.ids()) {
            if (id in current) continue
            val entry = analysed.get(id)
            val document = others[id]
            if (entry != null && document != null && contentOf(document) == entry.content) {
                keep += entry.texts
            } else {
                runCatching { analysed.remove(id) }
            }
        }
        val removed = store.retain(keep)
        if (removed > 0) log("PII detection: deleted the analysis of $removed text(s) no document has any more")
    }

    override fun close() {
        executor.shutdownNow()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }

    companion object {
        private val REDACTING = setOf(Release.REDACTED, Release.APPROVE_REDACTED)

        /**
         * The filed documents a cloud client could get redacted text of: their effective tier
         * releases `redacted` or `approve_redacted` to cloud trust. Newest first.
         */
        fun needsDetection(
            documents: List<Document>,
            policies: Policies,
            resolver: TierResolver,
        ): List<Document> =
            documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                .filter { Trust.CLOUD.release(policies, resolver.resolve(it).effective) in REDACTING }
                .sortedByDescending { it.meta.date ?: LocalDate.MIN }
    }
}
