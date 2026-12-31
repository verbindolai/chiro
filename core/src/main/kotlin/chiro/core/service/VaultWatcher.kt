package chiro.core.service

import chiro.core.approval.Notifier
import chiro.core.classify.CloudClassifier
import chiro.core.init.NotAVault
import chiro.core.intake.Inbox
import chiro.core.intake.ReviewWorker
import chiro.core.journal.JournalEvent
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Keeps a [VaultService] in step with the folder: file-system notifications,
 * debounced, trigger a quick sync; a quick sync also runs every [quickEvery] in case a
 * notification was missed (network shares), and a full re-hash runs every [fullEvery], which
 * catches bit rot, with the trash purge; what the next purge deletes, it tells the owner of a day
 * ahead. The full scan's schedule survives restarts: the
 * first one runs [fullEvery] after the last ([VaultService.lastFullScan]), at the earliest
 * [firstFullAfter] after start. All syncs run one at a time on one thread.
 */
class VaultWatcher(
    private val service: VaultService,
    private val debounce: Duration = Duration.ofSeconds(2),
    private val quickEvery: Duration = Duration.ofMinutes(10),
    private val fullEvery: Duration = Duration.ofHours(24),
    /** The earliest the first full scan runs after start: start-up (index, OCR) goes first. */
    private val firstFullAfter: Duration = Duration.ofMinutes(5),
    private val clock: Clock = Clock.systemUTC(),
    private val onEvents: (List<JournalEvent>) -> Unit = {},
    /** After every sync, on the sync thread: the server wakes its OCR worker here. */
    private val onSynced: () -> Unit = {},
    /** The cloud classifier for the inbox's new files; asked after every sync. */
    private val classifier: () -> CloudClassifier? = { null },
    /** On the server the classifier reviews new files in the background, so no sync waits for it. */
    private val later: ReviewWorker? = null,
    /** Hears after each daily purge how many documents the next one deletes. */
    private val notifier: Notifier? = null,
) : AutoCloseable {
    private val vault = service.vault
    private val logger = System.getLogger("chiro.watcher")
    private val executor =
        ScheduledThreadPoolExecutor(1) { Thread(it, "chiro-vault-sync").apply { isDaemon = true } }.apply {
            // On close, drop waiting syncs but let a running one finish: no half-written index.
            executeExistingDelayedTasksAfterShutdownPolicy = false
            continueExistingPeriodicTasksAfterShutdownPolicy = false
        }
    private val watchService = vault.fileSystem.newWatchService()

    /** Whether the system tells of changes as they happen (inotify on Linux), not a poller's rounds later. */
    private val immediate = !watchService.javaClass.name.contains("Polling")
    private val keys = ConcurrentHashMap<WatchKey, Path>()
    private val watchThread = Thread(::watch, "chiro-vault-watch").apply { isDaemon = true }
    private var pending: ScheduledFuture<*>? = null

    @Volatile
    private var closed = false

    fun start(): VaultWatcher {
        // Watch first, then sync: a change during the first sync is noticed and synced after it.
        val everything = register(vault)
        watchThread.start()
        // Only a watcher told of every change at once, for the whole vault, may tell the service its
        // snapshot is current. Java polls on macOS, every few seconds: that one may not.
        service.watching(everything && immediate)
        executor.submit { sync(full = false) }.get()
        executor.scheduleWithFixedDelay({
            sync(full = false)
        }, quickEvery.toMillis(), quickEvery.toMillis(), TimeUnit.MILLISECONDS)
        val firstFull = firstFullScanDelay()
        logger.log(
            System.Logger.Level.INFO,
            "Next full scan and daily purge in ${say(firstFull)}, then every ${say(fullEvery)}",
        )
        executor.scheduleWithFixedDelay({
            sync(full = true)
        }, firstFull.toMillis(), fullEvery.toMillis(), TimeUnit.MILLISECONDS)
        return this
    }

    /** How long after start the first full scan runs: when it is due, but not before [firstFullAfter]. */
    internal fun firstFullScanDelay(): Duration {
        val due = service.lastFullScan?.plus(fullEvery) ?: return firstFullAfter
        return Duration.between(clock.instant(), due).coerceAtLeast(firstFullAfter)
    }

    override fun close() {
        closed = true
        service.watching(false)
        watchService.close()
        executor.shutdown()
        if (!executor.awaitTermination(60, TimeUnit.SECONDS)) executor.shutdownNow()
    }

    private fun watch() {
        while (!closed) {
            val key =
                try {
                    watchService.take()
                } catch (_: ClosedWatchServiceException) {
                    return
                } catch (_: InterruptedException) {
                    return
                }
            val dir = keys[key]
            var relevant = false
            for (event in key.pollEvents()) {
                if (event.kind() == OVERFLOW || dir == null) {
                    relevant = true
                    continue
                }
                val child = dir.resolve(event.context() as Path)
                if (isIgnored(child)) continue
                relevant = true
                if (event.kind() == ENTRY_CREATE && Files.isDirectory(child) && !register(child)) {
                    service.watching(false)
                }
            }
            if (!key.reset()) keys.remove(key)
            if (relevant) {
                service.noticed()
                scheduleSync()
            }
        }
    }

    @Synchronized
    private fun scheduleSync() {
        pending?.cancel(false)
        pending = executor.schedule({ sync(full = false) }, debounce.toMillis(), TimeUnit.MILLISECONDS)
    }

    private fun sync(full: Boolean) {
        val started = clock.instant()
        try {
            // New files in the inbox get their notes file and suggestion right after the sync that saw them.
            val events =
                service.sync(full) + Inbox(service, classifier(), later).intake() +
                    if (full) service.purgeTrash() else emptyList()
            if (events.isNotEmpty()) {
                // The server logs what they were (onEvents); this says which scan found them.
                logger.log(
                    System.Logger.Level.DEBUG,
                    "journalled ${events.size} change(s) found by a ${if (full) "full" else "quick"} scan",
                )
                onEvents(events)
            }
            onSynced()
            if (full) warnOfPurge(Duration.between(started, clock.instant()))
        } catch (e: NotAVault) {
            // Files came into an empty folder, or policies.yaml went: one line, and nothing written.
            logger.log(System.Logger.Level.ERROR, "vault sync refused: ${e.message}")
        } catch (e: Exception) {
            logger.log(System.Logger.Level.ERROR, "vault sync failed", e)
        }
    }

    /**
     * Tells the owner how many documents the next daily purge deletes, while they can still be
     * restored. That purge comes [fullEvery] from now, once its scan is through: about [scan], as
     * long as this one took. It counts with twice that, so that a purge just past midnight does not
     * delete what this notice left out.
     */
    private fun warnOfPurge(scan: Duration) {
        val notifier = notifier ?: return
        val next = clock.instant().plus(fullEvery).atZone(service.zone)
        val day = next.plus(scan.multipliedBy(2)).toLocalDate()
        val count = service.trash(day).count { it.due(day) }
        if (count == 0) return
        val (documents, them) = if (count == 1) "1 document" to "it" else "$count documents" to "them"
        notifier.notice(
            "chiro: $documents in the trash will be deleted soon",
            "The daily purge deletes $them for good on ${next.format(PURGE_TIME)}. " +
                "To keep ${if (count == 1) "it, restore it" else "any, restore them"} before then.",
            urgent = false,
            page = "/trash",
        )
    }

    /** Watches [start] and every folder below it; false when some could not be watched. */
    private fun register(start: Path): Boolean {
        var complete = true
        try {
            Files.walkFileTree(
                start,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (dir != vault && isIgnored(dir)) return FileVisitResult.SKIP_SUBTREE
                        keys[dir.register(watchService, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)] = dir
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult {
                        if (Files.isDirectory(file)) complete = false
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        } catch (e: IOException) {
            logger.log(System.Logger.Level.WARNING, "cannot watch $start; the periodic scan still covers it", e)
            complete = false
        }
        return complete
    }

    /** chiro's own writes (cache, logs) must not wake the watcher. Dot folders are not part of the vault, except the trash. */
    private fun isIgnored(path: Path): Boolean {
        val relative = vault.relativize(path).map { it.toString() }
        if (relative.isEmpty()) return false
        val first = relative[0]
        if (first.startsWith(".") && first != ".trash") return true
        return relative.size >= 3 &&
            first.startsWith("00") &&
            relative[1].startsWith("01 ") &&
            relative[2] in LOG_FOLDERS
    }

    companion object {
        private val LOG_FOLDERS = setOf("journal", "undo", "audit", "results")

        /** `21 December around 22:30`. */
        private val PURGE_TIME = DateTimeFormatter.ofPattern("d MMMM 'around' HH:mm", Locale.ENGLISH)

        /** `5 minutes`, `1 minute`, `24 hours`: whole minutes up to two hours, then whole hours. */
        internal fun say(d: Duration): String {
            val minutes = d.toMinutes()
            return when {
                minutes == 1L -> "1 minute"
                minutes < 120 -> "$minutes minutes"
                else -> "${d.toHours()} hours"
            }
        }
    }
}
