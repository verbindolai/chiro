package chiro.core.service

import chiro.core.intake.ExampleStore
import chiro.core.policy.Policies
import chiro.core.search.Embedder
import chiro.core.search.EmbeddingException
import chiro.core.search.SearchIndex
import chiro.core.vault.VaultSnapshot
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.exists

/**
 * Keeps the search [index] and its vectors in step with the vault, on threads of their own where
 * the server asks for that ([VaultService]'s `indexInBackground` and `embedInBackground`).
 * [snapshot] gives the service's newest snapshot; [locked] runs a block under the vault lock.
 */
internal class SearchUpkeep(
    private val index: SearchIndex,
    private val embedder: Embedder?,
    embedInBackground: Boolean,
    indexInBackground: Boolean,
    private val snapshot: () -> VaultSnapshot?,
    private val locked: (() -> Unit) -> Unit,
) {
    private val logger = System.getLogger("chiro.vault")

    private val embedding: ScheduledExecutorService? =
        if (embedInBackground && embedder != null) {
            Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-embed").apply { isDaemon = true } }
        } else {
            null
        }

    private val embeddingQueued = AtomicBoolean(false)

    /** The thread the index is rebuilt on, null when a change rebuilds it itself; [ExampleStore] shares it. */
    val indexer: ExecutorService? =
        if (indexInBackground) {
            Executors.newSingleThreadExecutor { Thread(it, "chiro-index").apply { isDaemon = true } }
        } else {
            null
        }

    /** The newest snapshot the index should show; the indexer takes it, so requests fold into one rebuild. */
    private val indexWanted = AtomicReference<VaultSnapshot?>(null)

    @Volatile
    private var embedProgress: Pair<Int, Int>? = null

    @Volatile
    private var embedFailure: String? = null

    /**
     * Where semantic search stands: `ready`, `building 312/2270` (chunks), `queued`, `waiting: …`
     * after a failure (it retries), `getting embeddinggemma from Ollama: 43%` while Ollama gets the
     * model, or `not built` in a `chiro` command; null without an embedder.
     */
    val semanticSearch: String?
        get() =
            when {
                embedder == null -> null
                embedder.status != null -> embedder.status
                index.hasVectors -> "ready"
                embedding == null -> "not built (chiro reindex builds it)"
                embedProgress != null -> embedProgress!!.let { (done, total) -> "building $done/$total" }
                embedFailure != null -> "waiting: $embedFailure"
                else -> "queued"
            }

    /** Queues one background embedding when the index lacks vectors; requests meanwhile fold into it. */
    fun scheduleEmbedding(delayMinutes: Long = 0) {
        val pool = embedding ?: return
        if (index.hasVectors) return
        if (embeddingQueued.compareAndSet(false, true)) pool.schedule(::embedPending, delayMinutes, TimeUnit.MINUTES)
    }

    /**
     * Embeds outside the lock, since it takes minutes, then rebuilds under it from the now complete
     * cache, which takes seconds. Changes that came in meanwhile queue the next round.
     */
    private fun embedPending() {
        embeddingQueued.set(false)
        val current = snapshot() ?: return
        try {
            index.embedMissing(current) { done, total -> embedProgress = done to total }
            embedFailure = null
        } catch (e: EmbeddingException) {
            embedFailure = e.message
            embedProgress = null
            scheduleEmbedding(delayMinutes = RETRY_MINUTES)
            return
        }
        embedProgress = null
        val now = snapshot() ?: return
        if (indexer != null) {
            refresh(now)
        } else {
            locked { snapshot()?.let { index.rebuild(it, embedMissing = false) } }
            scheduleEmbedding()
        }
    }

    /**
     * Rebuilds the index from [current]: at once, or with an [indexer] on its own thread and
     * outside the vault lock, so neither a change nor a reader waits for it. The first index of a
     * vault is built at once, so search has one from the start.
     */
    fun refresh(current: VaultSnapshot) {
        val pool = indexer
        if (pool == null || !index.exists) {
            index.rebuild(current, embedMissing = false)
            scheduleEmbedding()
            return
        }
        if (indexWanted.getAndSet(current) == null) {
            try {
                pool.execute(::indexPending)
            } catch (_: RejectedExecutionException) {
                indexWanted.set(null)
            }
        }
    }

    private fun indexPending() {
        val current = indexWanted.getAndSet(null) ?: return
        try {
            index.rebuild(current, embedMissing = false)
        } catch (e: Exception) {
            logger.log(System.Logger.Level.WARNING, "search index not rebuilt; the next change tries again", e)
        }
        scheduleEmbedding()
    }

    /** `search_model`, read on every sync so a change applies without a restart; the server only. */
    fun keepModel(current: VaultSnapshot) {
        if (embedding == null || embedder == null) return
        val keep = runCatching { Policies.of(current)?.searchModelKeep }.getOrNull() ?: return
        embedder.keepLoaded(keep)
    }

    private companion object {
        /** How long the server waits before it tries embedding again after the embedder failed. */
        const val RETRY_MINUTES = 10L
    }
}
