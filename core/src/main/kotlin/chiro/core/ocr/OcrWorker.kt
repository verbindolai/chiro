package chiro.core.ocr

import chiro.core.journal.JournalEvent
import chiro.core.vault.Location
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OCR for the inbox on the server, in the background. It runs on a thread of its own,
 * one document at a time, so neither the server's start nor the inbox intake waits for it: a new
 * scan gets its notes file and a first suggestion at once, its text and a better suggestion when
 * OCR is done. [wake] after every sync and every upload; a pass already waiting covers the next
 * wake too.
 */
class OcrWorker(
    private val ocr: VaultOcr,
    private val onEvents: (List<JournalEvent>) -> Unit = {},
) : AutoCloseable {
    private val logger = System.getLogger("chiro.ocr")
    private val executor =
        Executors.newSingleThreadExecutor {
            Thread(it, "chiro-ocr").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val waiting = AtomicBoolean(false)

    /** The inbox documents that OCR has yet to read, by id: without those it failed on. */
    fun unread(): Set<String> = ocr.candidates(setOf(Location.Zone.INBOX)).mapNotNull { it.document.meta.id }.toSet()

    /** Those the running pass has yet to read, by id, without asking for each file's need. */
    val left: Set<String> get() = ocr.left

    /** Whether a pass runs or is about to. */
    val busy: Boolean get() = waiting.get() || status == "working"

    /** `idle` or `working`, for the web app's overview. */
    @Volatile
    var status: String = "idle"
        private set

    fun wake() {
        if (!waiting.compareAndSet(false, true)) return
        try {
            executor.execute {
                // Working before it stops waiting, so [busy] holds without a gap.
                status = "working"
                waiting.set(false)
                pass()
            }
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun pass() {
        try {
            val events = ocr.inbox { logger.log(System.Logger.Level.INFO, it) }
            ocr.clean()
            if (events.isNotEmpty()) onEvents(events)
        } catch (e: Exception) {
            logger.log(System.Logger.Level.ERROR, "OCR pass failed", e)
        } finally {
            status = "idle"
        }
    }

    /** Stops a running OCR (its processes are killed) and waits briefly for the thread to end. */
    override fun close() {
        executor.shutdownNow()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }
}
