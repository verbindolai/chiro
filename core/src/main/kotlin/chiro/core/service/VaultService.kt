package chiro.core.service

import chiro.core.chat.ChatClient
import chiro.core.classify.ClassifierClient
import chiro.core.encryption.Encryption
import chiro.core.encryption.EncryptionState
import chiro.core.encryption.KeyPin
import chiro.core.init.NotAVault
import chiro.core.init.VaultInitializer
import chiro.core.intake.ExampleStore
import chiro.core.intake.FilingRecorder
import chiro.core.intake.SuggestionStore
import chiro.core.journal.ArchiveTestRecord
import chiro.core.journal.AuditLog
import chiro.core.journal.ChangeDetector
import chiro.core.journal.FilingLog
import chiro.core.journal.Journal
import chiro.core.journal.JournalEvent
import chiro.core.journal.VaultState
import chiro.core.plan.Decrypt
import chiro.core.plan.Encrypt
import chiro.core.plan.ExpiredPlan
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.PlanStore
import chiro.core.plan.UndoRecord
import chiro.core.policy.Policies
import chiro.core.search.Embedder
import chiro.core.search.SearchIndex
import chiro.core.text.TextExtractor
import chiro.core.text.Thumbnails
import chiro.core.util.DurableFile
import chiro.core.vault.FingerprintCache
import chiro.core.vault.Location
import chiro.core.vault.NotesCache
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * One vault on the server: keeps chiro's knowledge of it in step with the folder. [sync] reads
 * the vault, journals what changed since the last known state (also across restarts), saves the
 * new state and refreshes the search index, then repairs what fell out of step ([IdentityRepair]). Changes chiro
 * makes itself go through plans ([propose], [apply], [undo]); they
 * are journalled once, under the plan, never again as outside changes. Everything it keeps besides
 * the logs lives in `.chiro/` and is rebuilt when missing.
 */
class VaultService(
    val vault: Path,
    private val clock: Clock = Clock.systemUTC(),
    /** Vectors for semantic search; by default the Ollama in `CHIRO_OLLAMA_URL`, if set. */
    private val embedder: Embedder? = Embedder.fromEnvironment(),
    /**
     * Whether this service embeds what the index lacks, on a thread of its own: the server. A
     * change never waits for embedding; until the vectors are complete, search is full text. Without
     * it (a `chiro` command), changes leave the index full text until the server or `chiro reindex`
     * embeds.
     */
    embedInBackground: Boolean = false,
    /** Whether a sync makes the identity repairs itself ([IdentityRepair]). */
    private val repair: Boolean = true,
    /**
     * Whether the search index is rebuilt on a thread of its own after a change: the server. A
     * change then never waits for the index, which on a large vault on a slow disk takes seconds,
     * and holds no lock while it is rebuilt; search answers from the last index meanwhile. Without
     * it (a `chiro` command, tests), the index is current when a change returns.
     */
    indexInBackground: Boolean = false,
    /**
     * Where "today" is: the trash's days, holds and the dates chiro writes. The system's zone,
     * which `TZ` sets in the container.
     */
    val zone: ZoneId = ZoneId.systemDefault(),
    /**
     * Where the public key is noted that encryption was turned on with, outside the vault: the
     * server's and the `chiro` command's own vault have one. Without it (a scratch vault, a test)
     * `encryption.yaml` is taken as it reads.
     */
    val keyPin: KeyPin? = null,
) {
    private val logger = System.getLogger("chiro.vault")
    private val cacheDir = vault.resolve(".chiro")
    private val fingerprints = FingerprintCache(cacheDir.resolve("fingerprints.json"))
    private val stateFile = cacheDir.resolve("state.json")
    private val fullScanFile = cacheDir.resolve("full-scan")
    private val plans = PlanStore(cacheDir.resolve("plans"))
    private val lock = VaultLock(vault, cacheDir)
    private val logs = VaultLogs(vault, cacheDir, clock)
    private val trash = VaultTrash(vault, zone)
    private val setAside = SetAsideFiles(vault, cacheDir)
    private val encryptionWatch = EncryptionWatch(keyPin)
    val index = SearchIndex(vault, embedder)

    /** What each source suggested for the inbox's documents, for [record]. */
    internal val suggestions = SuggestionStore(cacheDir.resolve("suggestions"))
    private val search =
        SearchUpkeep(index, embedder, embedInBackground, indexInBackground, { snapshot }, { lock.held(it) })

    /** The notes files earlier scans read: a scan reads only those that changed. */
    private val notes = NotesCache()

    /** How many changes a [VaultWatcher] has noticed in the folder so far ([noticed]). */
    private val noticed = AtomicLong()

    /** [noticed] when the scan of the current snapshot began: it shows every change noticed before. */
    @Volatile
    private var scannedAt = -1L

    /** [noticed] when the last scan began; it becomes [scannedAt] once that scan is the snapshot. */
    private var scanMark = -1L

    /** Whether a [VaultWatcher] reports every change in the folder ([watching]). */
    @Volatile
    private var watched = false

    /**
     * The filed documents as the suggester learns from them, kept between uploads and brought up to
     * date after each sync. With [indexInBackground] the indexer's thread does that after
     * the index, whose text cache it reads; an upload then only reads its own files.
     */
    val examples = ExampleStore(vault, cacheDir.resolve("text"), search.indexer)

    /**
     * Where semantic search stands: `ready`, `building 312/2270` (chunks), `queued`, `waiting: …`
     * after a failure (it retries), `getting embeddinggemma from Ollama: 43%` while Ollama gets the
     * model, or `not built` in a `chiro` command; null without an embedder.
     */
    val semanticSearch: String? get() = search.semanticSearch

    @Volatile
    var snapshot: VaultSnapshot? = null
        private set

    @Volatile
    var lastSync: Instant? = null
        private set

    /**
     * When the last full scan finished, kept in `.chiro/full-scan` so a restart does not put the
     * next one (and the trash purge that comes with it) off by another day; null when none has.
     */
    val lastFullScan: Instant?
        get() = runCatching { Instant.parse(fullScanFile.readText().trim()) }.getOrNull()

    /**
     * Reads the vault, records what changed and makes chiro's own repairs. [full] re-hashes every
     * file instead of trusting the fingerprint cache: slower, but it catches bit rot.
     */
    @Synchronized
    fun sync(full: Boolean = false): List<JournalEvent> = lock.held { syncLocked(full) }

    /**
     * The owner says the change to the document [id], which a full scan took for damage
     * ([VaultSnapshot.rot]), was their own: the file gets a new modification time, and chiro accepts
     * its bytes as those of any edit. False when nothing is in doubt about it, or chiro cannot
     * accept it: an encrypted file, or one in the trash.
     */
    @Synchronized
    fun acceptChange(id: String): Boolean =
        lock.held {
            syncLocked(full = false)
            val document = snapshot!!.document(id)
            val accepts =
                document != null &&
                    document.path in snapshot!!.rot &&
                    !document.encrypted &&
                    document.location.zone in setOf(Location.Zone.VAULT, Location.Zone.INBOX)
            if (accepts) {
                val file = vault.resolve(document!!.path)
                // Later than the noted time in any case, also on a disk that keeps whole seconds.
                val noted = Files.getLastModifiedTime(file).toInstant()
                Files.setLastModifiedTime(file, FileTime.from(maxOf(clock.instant(), noted.plusSeconds(2))))
                syncLocked(full = false)
            }
            accepts && document!!.path !in snapshot!!.rot
        }

    private fun syncLocked(full: Boolean): List<JournalEvent> {
        val started = System.nanoTime()
        expireLocked()
        val scanned = scan(full)
        setAside.clearEncrypting(scanned)
        encryptionWatch.check(scanned)
        val scannedIn = millisSince(started)
        val state = VaultState.of(scanned)
        val previous = VaultState.load(stateFile)
        val events = previous?.let { ChangeDetector.diff(it, state) } ?: emptyList()
        val written = logs.journal(scanned)?.append(events) ?: events
        // Nothing changed: the file on disk says the same; a slow disk need not take it again.
        if (state != previous) state.save(stateFile)
        snapshot = scanned
        scannedAt = scanMark
        search.keepModel(scanned)
        lastSync = clock.instant()
        if (full && scanned.rot.isNotEmpty()) {
            logger.log(
                System.Logger.Level.WARNING,
                "${scanned.rot.size} file(s) have other bytes under the same size and modification time, " +
                    "damage more likely than an edit; their sha256 stays (chiro doctor lists them). Restore " +
                    "them from a backup, or touch them to accept the bytes: ${scanned.rot.sorted().take(5)}",
            )
        }
        val repaired = if (repair) repairLocked(previous) else emptyList()
        if (repaired.isEmpty() &&
            (events.isNotEmpty() || !index.exists)
        ) {
            search.refresh(scanned)
        } else {
            search.scheduleEmbedding()
        }
        // After the index on the same thread: the texts of newly filed PDFs are in its cache by then.
        examples.refreshLater(snapshot!!)
        if (full) tidy(scanned)
        val took = millisSince(started)
        logger.log(
            if (took >= SLOW_MILLIS) System.Logger.Level.INFO else System.Logger.Level.DEBUG,
            "${if (full) "full" else "quick"} sync in $took ms (scan $scannedIn ms), ${written.size + repaired.size} event(s)",
        )
        return written + repaired
    }

    /** What a full sync does besides reading: removes what the logs and caches need not keep any more. */
    private fun tidy(scanned: VaultSnapshot) {
        // No log in the vault keeps text of a document that is encrypted.
        logs.forgetEncrypted(snapshot!!)
        // Text read from PDFs that are gone, or by an older version of the check.
        val pruned = TextExtractor.prune(cacheDir.resolve("text"), scanned.hashes.values.toSet())
        if (pruned > 0) logger.log(System.Logger.Level.INFO, "removed $pruned cached text(s) no document needs")
        // Pictures of files that are gone or changed.
        val thumbs = Thumbnails.prune(cacheDir.resolve("thumbs"), scanned.hashes.values.toSet())
        if (thumbs > 0) logger.log(System.Logger.Level.INFO, "removed $thumbs cached picture(s) no document needs")
        // What the cloud classifier's calls sent and got back, kept for `keep_sent` days, and each
        // chat's by its own entry (the default for a chat that is revoked).
        val days = ClassifierClient.of(scanned)?.keepSent ?: AuditLog.KEEP_SENT_DAYS
        val chats = ChatClient.of(scanned).associate { it.id to it.keepSent }
        val sent =
            AuditLog.pruneSent(cacheDir.resolve(AuditLog.SENT), days, clock.instant()) +
                AuditLog.pruneSentOfChats(cacheDir.resolve(AuditLog.SENT), clock.instant()) {
                    chats[it] ?: AuditLog.KEEP_SENT_DAYS
                }
        if (sent > 0) {
            logger.log(
                System.Logger.Level.INFO,
                "removed $sent text(s) a model was sent or sent back, past their keep_sent days",
            )
        }
        val inbox =
            scanned.documents.filter { it.location.zone == Location.Zone.INBOX }.mapNotNullTo(
                mutableSetOf(),
            ) { it.meta.id }
        suggestions.prune(inbox, logs.encryptedOf(scanned).first, clock.instant())
        // Files a browser decrypted for a plan that is gone.
        val waiting = pendingPlans().map { it.id }.toSet()
        setAside.clearDecryptedExcept(waiting, scanned)
        runCatching { fullScanFile.writeText(clock.instant().toString()) }
    }

    /**
     * Whether the snapshot shows the folder as it is: a [VaultWatcher] watches it and has noticed
     * nothing since the last scan began. A change then skips the sync before it.
     */
    private fun current(): Boolean = watched && snapshot != null && noticed.get() == scannedAt

    /**
     * Read a selection and its policies together. A preview must never run repairs or publish a partial scan.
     *
     * [asScanned] lets a device that fetches file after file reuse the last scan while the watcher
     * vouches for it. A change reaches the watcher a moment late, so [asScanned] holds what [read]
     * depends on against the disk itself; without it every read scans.
     */
    fun <T> readComplete(
        asScanned: ((VaultSnapshot) -> Boolean)? = null,
        read: (VaultSnapshot) -> T,
    ): T =
        lock.held {
            repeat(SCAN_ATTEMPTS) {
                val before = noticed.get()
                val known = complete?.takeIf { watched && it.noticed == before && it.basis === snapshot }?.scan
                val scan =
                    known?.takeIf { asScanned?.invoke(it) == true }
                        ?: VaultScanner(
                            vault,
                            cache = FingerprintCache(cacheDir.resolve("fingerprints.json")),
                            requireComplete = true,
                        ).scan()
                val result = read(scan)
                if (before == noticed.get()) {
                    complete = CompleteScan(before, snapshot, scan)
                    return@held result
                }
            }
            error("The vault keeps changing during the scan.")
        }

    /** A complete scan, when it began ([noticed]) and chiro's own snapshot then: its changes replace that one. */
    private class CompleteScan(
        val noticed: Long,
        val basis: VaultSnapshot?,
        val scan: VaultSnapshot,
    )

    private var complete: CompleteScan? = null

    /** The snapshot, synced first unless the watcher vouches for it: outside changes are journalled before ours. */
    private fun currentLocked(): VaultSnapshot {
        if (!current()) syncLocked(false)
        return snapshot!!
    }

    /**
     * A [VaultWatcher] reports every change it sees from now on ([on]), or stopped watching. Only
     * a watcher that registered the whole vault may vouch for it.
     */
    fun watching(on: Boolean) {
        watched = on
    }

    /** The watcher saw a file or folder change: the next change syncs before it. */
    fun noticed() {
        noticed.incrementAndGet()
    }

    /**
     * Proposes and applies chiro's repairs as one plan by `chiro`, journalled and in the undo log.
     * A repair the engine refuses is left out (and logged), so the others still go ahead.
     */
    private fun repairLocked(previous: VaultState?): List<JournalEvent> {
        val current = snapshot!!
        val ops = IdentityRepair(vault, current) { lastKnownPath(it, previous, current) }.ops()
        if (ops.isEmpty()) return emptyList()
        val engine = engine(current)
        val plan =
            try {
                engine.propose(ops, by = CHIRO)
            } catch (_: PlanRejected) {
                val possible =
                    ops.filter { op ->
                        runCatching { engine.propose(listOf(op), by = CHIRO) }
                            .onFailure { logger.log(System.Logger.Level.WARNING, "no repair: ${it.message}") }
                            .isSuccess
                    }
                if (possible.isEmpty()) return emptyList()
                engine.propose(possible, by = CHIRO)
            }
        val applied =
            try {
                engine.apply(plan)
            } catch (e: Exception) {
                logger.log(System.Logger.Level.WARNING, "repairs not applied", e)
                rebaseline()
                return emptyList()
            }
        val written = logs.journal(current)?.append(applied.events) ?: applied.events
        logs.forgetText(current, applied.sealed, applied.notesOnly, plan)
        logs.undoLog(current)?.append(applied.undo)
        rebaseline()
        logger.log(System.Logger.Level.INFO, "repaired: ${plan.effects.joinToString("; ") { it.summary }}")
        return written
    }

    /**
     * Writes `filed` into the notes files of documents the journal shows filed, but that
     * have none: filed before chiro wrote the key, or moved into their ID folder outside chiro
     * ([FiledBackfill]). One plan by `chiro`, journalled and in the undo log, like the repairs; the
     * server runs it once at its start. Nothing to write gives no plan, so a second run does nothing.
     */
    @Synchronized
    fun backfillFiled(): List<JournalEvent> =
        lock.held {
            val current = currentLocked()
            val journal = logs.journal(current) ?: return@held emptyList()
            val ops = FiledBackfill(current, journal.read(), zone).ops()
            if (ops.isEmpty()) return@held emptyList()
            val engine = engine(current)
            val applied =
                try {
                    engine.apply(engine.propose(ops, by = CHIRO))
                } catch (e: Exception) {
                    logger.log(System.Logger.Level.WARNING, "filed: not written from the journal", e)
                    rebaseline()
                    return@held emptyList()
                }
            val written = journal.append(applied.events)
            logs.undoLog(current)?.append(applied.undo)
            rebaseline()
            logger.log(System.Logger.Level.INFO, "filed: written from the journal into ${ops.size} notes file(s)")
            written
        }

    /** Where document [id] was last seen: in the state before this sync, else in the journal. */
    private fun lastKnownPath(
        id: String,
        previous: VaultState?,
        current: VaultSnapshot,
    ): String? =
        previous?.documents?.singleOrNull { it.id == id }?.path
            ?: IdentityRepair.lastPathsFromJournal(current)(id)

    /** Deletes the plans nobody approved within [PlanEngine.MAX_AGE]. */
    private fun expireLocked() {
        val now = clock.instant()
        val expired = plans.pending().filter { PlanEngine.expired(it, now) }
        for (plan in expired) {
            plans.delete(plan.id)
            logger.log(System.Logger.Level.INFO, "plan ${plan.id} by ${plan.by} expired, never applied")
        }
        decided(expired)
    }

    /**
     * Checks [ops] and stores the plan for review; changes nothing in the vault. [risks] adds what
     * the caller found for the reviewer to the risks the engine works out. The same change by the
     * same [by] while such a plan still waits gives that plan back instead of a second one
     * ([Plan.sameChange]).
     */
    @Synchronized
    fun propose(
        ops: List<Op>,
        by: String,
        risks: List<String> = emptyList(),
    ): Plan = proposal(ops, by, risks).plan

    /** What [proposal] gave back: a new plan, or the same change that already waited ([reused]). */
    data class Proposal(
        val plan: Plan,
        val reused: Boolean,
    )

    /** [propose], saying whether the plan already waited: a client's plan is announced only once. */
    @Synchronized
    fun proposal(
        ops: List<Op>,
        by: String,
        risks: List<String> = emptyList(),
    ): Proposal =
        lock.held {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            store(
                engine(current)
                    .propose(ops, by)
                    .let { if (risks.isEmpty()) it else it.copy(risks = it.risks + risks) },
            )
        }

    /** Saves [plan] for review, unless the same change already waits: then that one. */
    private fun store(plan: Plan): Proposal {
        pendingPlans().firstOrNull { it.sameChange(plan) }?.let { return Proposal(it, reused = true) }
        plans.save(plan)
        return Proposal(plan, reused = false)
    }

    /**
     * Plans waiting for review, without those older than [PlanEngine.MAX_AGE]; the next sync deletes
     * them. A reader never waits for the vault lock: a change on a busy server can hold it for
     * seconds, and the app's lists and counts must answer meanwhile.
     */
    fun pendingPlans(): List<Plan> {
        val now = clock.instant()
        return plans.pending().filterNot { PlanEngine.expired(it, now) }
    }

    /**
     * Who made plan [planId] and where it stands: `pending`, or `applied` (from the undo log);
     * null when chiro has no trace of it: rejected, expired, or never made.
     */
    fun planStatus(planId: String): Pair<String, String>? {
        plan(planId)?.let { return it.by to "pending" }
        val snapshot = snapshot ?: return null
        return logs.undoLog(snapshot)?.find(planId)?.let { it.by to "applied" }
    }

    /** Pending plan [planId]; null when there is none, or it has expired. */
    fun plan(planId: String): Plan? = plans.load(planId)?.takeUnless { PlanEngine.expired(it, clock.instant()) }

    @Synchronized
    fun reject(planId: String) {
        val plan = lock.held { plans.load(planId).also { plans.delete(planId) } }
        plan?.let { decided(listOf(it)) }
    }

    /** What stands of the vault's encryption now: on, off, or on and refused, with the reason. */
    fun encryptionState(current: VaultSnapshot? = snapshot): EncryptionState =
        current?.let { EncryptionState.of(it, keyPin) } ?: EncryptionState(null, null)

    /**
     * Calls [listener] with a sentence for the owner when `encryption.yaml` no longer is what
     * chiro turned on (gone, unreadable, another key), and when chiro notes the key of a vault
     * that came with encryption on. The server sends it as an urgent push.
     */
    fun onEncryptionAlert(listener: (String) -> Unit): AutoCloseable = encryptionWatch.onAlert(listener)

    /**
     * Changes `encryption.yaml` as [changeSystemFile] does, and with it the key chiro noted:
     * turning encryption on notes the new file's public key, turning it off forgets it, all under
     * the vault lock, so no sync sees one without the other. A change in between (a passkey let in
     * or stopped) leaves the noted key alone.
     */
    @Synchronized
    fun changeEncryption(
        edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String?, List<JournalEvent>>,
    ): List<JournalEvent> =
        lock.held {
            val noted = keyPin?.read()
            try {
                changeSystemFile(Encryption.FILE) { text, current ->
                    val (next, events) = edit(text, current)
                    keyPin?.let { pin ->
                        when {
                            next == null -> pin.clear()
                            text == null ->
                                runCatching { pin.write(Encryption.parse(next).recipient) }.getOrElse {
                                    throw KeyPin.NotNoted(
                                        "chiro cannot note the encryption key in ${pin.folder} " +
                                            "(${it.message ?: it.javaClass.simpleName}), so encryption is not " +
                                            "turned on: chiro must be able to write that folder",
                                        it,
                                    )
                                }
                        }
                    }
                    next to events
                }
            } catch (e: Exception) {
                runCatching { keyPin?.let { pin -> if (noted == null) pin.clear() else pin.write(noted) } }
                throw e
            }
        }

    /** Who hears of a plan once it is decided: applied, rejected, dropped as moot or expired. */
    private val deciders = CopyOnWriteArrayList<(Plan) -> Unit>()

    /**
     * Calls [listener] with each plan once it is applied, rejected, dropped as moot or
     * expired; a mirror runs then, so a device sees the answer at once. Closing the
     * handle stops it. A listener's failure is logged and changes nothing.
     */
    fun onPlanDecided(listener: (Plan) -> Unit): AutoCloseable {
        deciders += listener
        return AutoCloseable { deciders -= listener }
    }

    private fun decided(plans: List<Plan>) {
        for (plan in plans) {
            // What the browser decrypted for it: taken by the plan, or not needed any more.
            if (plan.ops.any { it is Decrypt }) {
                setAside.clearDecrypted(plan.id, snapshot)
            }
            for (listener in deciders) {
                runCatching { listener(plan) }
                    .onFailure { logger.log(System.Logger.Level.WARNING, "plan ${plan.id}: a listener failed", it) }
            }
        }
    }

    /** Whether Apply would refuse [plan] because a file it was made against changed since; read from disk now. */
    fun stale(plan: Plan): Boolean {
        val current = snapshot ?: return false
        return engine(current).stale(plan)
    }

    /**
     * Applies an approved plan. Outside changes made since the last sync are journalled first, so
     * the plan's own events are the only ones it adds; then the new state becomes the baseline.
     */
    @Synchronized
    fun apply(planId: String): List<JournalEvent> = applyPlan(planId).events

    /** What [applyPlan] did: the plan's journal events, and the waiting plans it made moot. */
    data class ApplyResult(
        val events: List<JournalEvent>,
        val dropped: List<Plan>,
        /** The plan applied. */
        val plan: Plan? = null,
    )

    /** [apply], also naming the other waiting plans it made moot and dropped. */
    @Synchronized
    fun applyPlan(planId: String): ApplyResult {
        val result = lock.held { applyLocked(planId) }
        decided(listOfNotNull(result.plan) + result.dropped)
        return result
    }

    private fun applyLocked(planId: String): ApplyResult {
        val phases = Phases()
        val plan = plans.load(planId) ?: throw IllegalArgumentException("no pending plan $planId")
        if (PlanEngine.expired(plan, clock.instant())) {
            plans.delete(planId)
            throw ExpiredPlan(planId)
        }
        // Outside changes are journalled first, unless the watcher vouches there are none.
        val vouched = current()
        val current = currentLocked()
        phases.mark(if (vouched) "sync skipped" else "sync")
        // The vectors of what the plan encrypts, found while its text can still be read.
        val sealed = plan.ops.filterIsInstance<Encrypt>().mapNotNull { current.document(it.doc) }
        val forgetVectors = if (sealed.isEmpty()) null else index.vectorsOf(sealed, current.folderNotes)
        val applied =
            try {
                engine(current).apply(plan)
            } catch (e: Exception) {
                rebaseline()
                throw e
            }
        forgetVectors?.invoke()
        phases.mark("plan")
        val written = logs.journal(current)?.append(applied.events) ?: applied.events
        logs.forgetText(current, applied.sealed, applied.notesOnly, plan)
        logs.undoLog(current)?.append(applied.undo)
        plans.delete(planId)
        record(plan, current)
        phases.mark("logs")
        rebaseline(phases)
        val dropped = dropMootLocked(plan)
        phases.mark("moot")
        // One line per applied plan: where a change's time goes, on the server too.
        logger.log(
            System.Logger.Level.INFO,
            "applied plan $planId by ${plan.by} (${plan.ops.size} operation(s)) in ${phases.total} ms: $phases",
        )
        return ApplyResult(written, dropped, plan)
    }

    /**
     * Notes how good the suggestions were for the documents [plan] filed from the inbox of [before].
     * The filing is done by now: a failure here is logged, without a word of the document, and
     * changes nothing.
     */
    private fun record(
        plan: Plan,
        before: VaultSnapshot,
    ) {
        try {
            val created = { since: Instant ->
                logs
                    .journal(before)
                    ?.since(since)
                    .orEmpty()
                    .filter { it.type == JournalEvent.FOLDER_CREATED }
                    .mapNotNullTo(mutableSetOf()) { it.path }
            }
            val records = FilingRecorder(vault, suggestions, created).records(plan, before)
            logs.results(before)?.append(records)
        } catch (e: Exception) {
            logger.log(System.Logger.Level.WARNING, "a filing was not recorded: ${e.javaClass.simpleName}")
        }
        plan.ops.filterIsInstance<Encrypt>().forEach { suggestions.forget(it.doc) }
    }

    /**
     * Drops the waiting plans that applying [applied] made moot: stale, so Apply would
     * refuse them, and with every operation already done. Like a rejection, that is not journalled;
     * the log names each one.
     */
    private fun dropMootLocked(applied: Plan): List<Plan> {
        val current = snapshot ?: return emptyList()
        val engine = engine(current)
        val moot =
            pendingPlans().filter { other ->
                other.id != applied.id &&
                    runCatching { engine.done(other) && engine.stale(other) }
                        .onFailure { logger.log(System.Logger.Level.WARNING, "plan ${other.id} not checked", it) }
                        .getOrDefault(false)
            }
        for (other in moot) {
            plans.delete(other.id)
            logger.log(
                System.Logger.Level.INFO,
                "plan ${other.id} by ${other.by} dropped: plan ${applied.id} did all it would do",
            )
        }
        return moot
    }

    /**
     * Takes the plain file of document [docId] that the owner's browser decrypted for the waiting
     * plan [planId], which holds a `decrypt` of it, and keeps it in `.chiro/decrypt/` until the plan
     * is applied or dropped. The server has no key and cannot check the file by decrypting: it
     * takes only bytes whose SHA-256 is the `plain_sha256` the document's notes file kept, so a
     * plan can put nothing but the document's own file back. Throws [IllegalArgumentException],
     * saying why, for anything else.
     */
    fun stageDecrypted(
        planId: String,
        docId: String,
        input: InputStream,
    ) {
        val plan = plan(planId) ?: throw IllegalArgumentException("no pending plan $planId")
        require(plan.ops.any { it is Decrypt && it.doc == docId }) { "plan $planId does not decrypt $docId" }
        val doc = snapshot?.document(docId) ?: throw IllegalArgumentException("no document $docId")
        setAside.keepDecrypted(planId, docId, doc, input)
    }

    /** Whether the plain file of [docId] waits for plan [planId] ([stageDecrypted]). */
    fun decryptedStaged(
        planId: String,
        docId: String,
    ): Boolean = setAside.hasDecrypted(planId, docId)

    /** A new plan that reverses an applied one, for review like any other. */
    @Synchronized
    fun undo(
        planId: String,
        by: String = "user",
    ): Plan =
        lock.held {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            val found = logs.undoLog(current)?.find(planId) ?: throw IllegalArgumentException("no applied plan $planId")
            // Whatever the log still holds: no step writes earlier text of a document that is
            // encrypted today, where it would land in the readable notes beside the encrypted file.
            val (encrypted, files) = logs.encryptedOf(current)
            val record = found.withoutTextOf(encrypted, files)
            // chiro's repairs leave nothing to undo: the next sync would only make them again.
            if (record.inverse.isEmpty()) {
                throw IllegalArgumentException(
                    if (record.redacted) {
                        "plan $planId cannot be undone: the text it replaced left the undo log when its document " +
                            "was encrypted"
                    } else {
                        "plan $planId has nothing to undo"
                    },
                )
            }
            val plan = engine(current).propose(record.inverse, by)
            // Said in the plan: what it cannot bring back, because chiro kept no copy of it.
            val lost =
                "a document of the plan being undone is encrypted, or was: the text the plan replaced there does " +
                    "not come back, chiro kept no plain copy of it"
            store(if (record.redacted) plan.copy(risks = plan.risks + lost) else plan).plan
        }

    /**
     * Runs [block] while no plan applies and no sync writes: a backup's second pass reads the
     * vault so. Readers do not wait.
     */
    fun <T> exclusive(block: () -> T): T = lock.held(block)

    companion object {
        /** Who chiro's own scheduled jobs and repairs are, in plans and logs. */
        internal const val CHIRO = "chiro"

        /** A sync or apply that takes this long is logged at INFO, with where the time went. */
        private const val SLOW_MILLIS = 1000L

        /** How often a complete read starts over because the vault changed under it. */
        private const val SCAN_ATTEMPTS = 3

        private fun millisSince(start: Long) = (System.nanoTime() - start) / 1_000_000
    }

    /** Everything in the trash, with its purge day: the nearest `trash_retention_days` on its original path. */
    @Synchronized
    fun trash(today: LocalDate = today()): List<TrashEntry> =
        lock.held {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            trash.documents(current, today)
        }

    /** The folder notes in the trash, with their purge day. */
    @Synchronized
    fun trashedFolders(today: LocalDate = today()): List<TrashedFolderEntry> =
        lock.held {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            trash.folders(current, today)
        }

    /**
     * Deletes trashed documents for good, the only way chiro removes a file: those
     * whose retention has run out, or with [everything], every one that is not held ("Empty
     * trash"). Retention is the nearest `trash_retention_days` on the original path, else
     * `trash.retention_days`; a held document stays. Each purge is journalled, by [by]: `chiro`
     * for the daily job, `user` when you empty the trash.
     */
    @Synchronized
    fun purgeTrash(
        today: LocalDate = today(),
        by: String = "chiro",
        everything: Boolean = false,
        /** Only these documents (by id), due or not; held ones still stay. */
        only: Set<String>? = null,
    ): List<JournalEvent> =
        lock.held {
            val current = currentLocked()
            if (Policies.of(current) == null) return@held emptyList()
            val purged = trash.purge(current, today, by, everything, only)
            val written = logs.journal(current)?.append(purged) ?: purged
            if (purged.isNotEmpty()) rebaseline()
            written
        }

    private fun today(): LocalDate = LocalDate.now(clock.withZone(zone))

    /**
     * Changes a file in `00-09 System/01 …` beside `policies.yaml`, such as `clients.yaml`, under
     * the vault lock: [edit] gets the file's text (null when it does not exist yet) and the current
     * snapshot, and returns the new text (null removes the file) and the events to journal. Outside changes are journalled
     * first; the file is replaced in one step, then the events are journalled, and the known state
     * takes the new file, so the next sync does not journal the change again as an outside one.
     * Only the vault owner's tools call this.
     */
    @Synchronized
    fun changeSystemFile(
        name: String,
        edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String?, List<JournalEvent>>,
    ): List<JournalEvent> =
        lock.held {
            val current = currentLocked()
            val folder = logs.chiroFolder(current) ?: throw IllegalStateException("the vault has no policies.yaml")
            val file = folder.resolve(name)
            val (text, events) = edit(file.takeIf { it.exists() }?.readText(), current)
            val path = vault.relativize(file).joinToString("/")
            if (text == null) {
                Files.deleteIfExists(file)
                if (VaultState.isWatched(path)) VaultState.load(stateFile)?.withoutSystemFile(path)?.save(stateFile)
            } else {
                DurableFile.replace(file, text, temp = file.resolveSibling("$name.tmp"))
                if (VaultState.isWatched(path)) {
                    VaultState.load(stateFile)?.withSystemFile(path, VaultScanner.sha256(file))?.save(stateFile)
                }
            }
            // The snapshot does not show the new file: the next change reads the vault first.
            scannedAt = -1L
            logs.journal(current)?.append(events) ?: events
        }

    /**
     * Changes the folder note of [folder], the vault owner's settings for everything
     * below it, under the vault lock: [edit] gets the note's text (null when the folder has none
     * yet) and the current snapshot, and returns the new text and the events to journal. Outside
     * changes are journalled first; then the note is replaced in one step, the events are
     * journalled, and the new state becomes the baseline, so the next sync does not journal it
     * again. Only the owner's tools call this (the web app's folder settings).
     */
    @Synchronized
    fun changeFolderNote(
        folder: String,
        edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String, List<JournalEvent>>,
    ): List<JournalEvent> =
        lock.held {
            val current = currentLocked()
            val dir = vault.resolve(folder).normalize()
            require(dir.startsWith(vault.normalize()) && Files.isDirectory(dir)) { "no folder $folder" }
            require(Location.of(folder).zone == Location.Zone.VAULT) { "$folder is not a folder of the filed area" }
            val name = folder.substringAfterLast('/')
            val file = dir.resolve("$name.md")
            require(file.exists() || current.folderNotes[folder] == null) {
                "the folder's note is not named after the folder; chiro doctor shows it, rename it first"
            }
            val (text, events) = edit(file.takeIf { it.exists() }?.readText(), current)
            DurableFile.replace(file, text, temp = dir.resolve(".$name.md.tmp"))
            val written = logs.journal(current)?.append(events) ?: events
            rebaseline()
            written
        }

    /**
     * Makes a new vault in the folder this service watches, under the vault lock, and reads it:
     * [make] writes it. Refused unless the folder is empty ([VaultFolder.BLANK]), so a
     * vault, or a folder of someone's files, is never written into.
     */
    @Synchronized
    fun create(make: (Path) -> Unit): List<JournalEvent> =
        lock.held {
            require(
                VaultInitializer.isBlank(vault),
            ) { "the vault folder is not empty: it holds a vault or other files" }
            make(vault)
            syncLocked(full = false)
        }

    fun journal(): Journal? = snapshot?.let { logs.journal(it) }

    /** Every applied plan in the undo log, oldest first: what the web app lists to undo. */
    fun appliedPlans(): List<UndoRecord> = snapshot?.let { logs.undoLog(it) }?.all().orEmpty()

    /** How good the suggestions were, in `00-09 System/01 …/results/`; null for a vault without policies.yaml. */
    fun results(): FilingLog? = snapshot?.let { logs.results(it) }

    /** Notes the result of a test on the archive. */
    fun recordTest(test: ArchiveTestRecord) {
        lock.held { results()?.append(test) }
    }

    /** Deletes what [results] holds. What was suggested for documents still in the inbox stays. */
    fun deleteResults() {
        lock.held { results()?.clear() }
    }

    /** The audit log in `00-09 System/01 …/audit/`; null for a vault without policies.yaml. */
    fun audit(): AuditLog? = snapshot?.let { logs.audit(it) }

    val filedDocuments: Int get() = snapshot?.documents?.count { it.location.zone == Location.Zone.VAULT } ?: 0
    val inboxDocuments: Int get() = snapshot?.documents?.count { it.location.zone == Location.Zone.INBOX } ?: 0

    /** How many times this service has read the whole vault: what a change costs, for tests. */
    @Volatile
    internal var scans = 0
        private set

    /** Reads the vault; changes the watcher notices from now on make the snapshot stale again. */
    private fun scan(full: Boolean = false): VaultSnapshot {
        scanMark = noticed.get()
        scans++
        val scanned =
            VaultScanner(
                vault,
                verifyHashes = true,
                cache = fingerprints,
                trustCache = !full,
                notes = notes,
            ).scan()
        // [locked] looked before the scan. Files that came into an empty folder since are in the
        // scan, and nothing of it may be written there: no fingerprints, no state, no index. Asked
        // again after it, a file that comes later was not scanned, as if it came after this sync.
        NotAVault.of(vault)?.let { throw it }
        fingerprints.save(scanned.hashes.keys)
        return scanned
    }

    /** Takes the vault as it is now as the known state, without journalling: chiro made the change. */
    private fun rebaseline(phases: Phases? = null) {
        val scanned = scan()
        phases?.mark("scan")
        VaultState.of(scanned).save(stateFile)
        snapshot = scanned
        scannedAt = scanMark
        search.keepModel(scanned)
        lastSync = clock.instant()
        phases?.mark("state")
        search.refresh(scanned)
        phases?.mark("index")
    }

    private fun engine(snapshot: VaultSnapshot): PlanEngine {
        // Read anew for every plan: the file may have changed since the last sync.
        val encryption = EncryptionState.of(snapshot, keyPin)
        return PlanEngine(vault, snapshot, Policies.of(snapshot), clock, zone, encryption.active, encryption.refused)
    }
}
