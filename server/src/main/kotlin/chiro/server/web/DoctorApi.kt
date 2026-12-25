package chiro.server.web

import chiro.core.approval.Notifier
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.Doctor
import chiro.core.service.IdentityRepair
import chiro.core.service.KeptDuplicates
import chiro.core.service.NotAnAttack
import chiro.core.service.VaultService
import chiro.core.text.PdfFlags
import chiro.core.vault.CacheDir
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A document a finding is about, as the page names it. */
@Serializable
data class DoctorDocument(
    val id: String? = null,
    val path: String,
    val title: String,
    /** The file's SHA-256: equal for documents with the same bytes. */
    val sha256: String? = null,
)

/** One finding: where, what, and the document it is about, for a link. */
@Serializable
data class DoctorFinding(
    val path: String,
    val message: String,
    /** The document's id when the finding is about a document or its notes file. */
    val document: String? = null,
    /** That document's title. */
    val title: String? = null,
    /** For documents with the same bytes: all of them. */
    val copies: List<DoctorDocument> = emptyList(),
    /** For a tier with no effect: the one that is set, and the stricter one that counts. */
    val tier: String? = null,
    val above: String? = null,
    /** … and whether that comes from a rule, not from a folder. */
    val byRule: Boolean = false,
    /** A file that changed under the same size and time: the owner can say the change was theirs. */
    val damaged: Boolean = false,
    /** For a PDF with hidden content: the flags it lacks, or those the owner ignores, and what the check found. */
    val flags: List<String> = emptyList(),
    val found: String? = null,
)

/** The findings of one kind, with what it means and what to do. */
@Serializable
data class DoctorKind(
    /** `hash_mismatch`, `number_gap`, … */
    val code: String,
    val label: String,
    /** Valid by the spec, worth a look; it does not fail the check. */
    val notice: Boolean,
    val meaning: String,
    val action: String,
    val findings: List<DoctorFinding>,
)

/** A finished check, as `.chiro/doctor/report.json` keeps it. */
@Serializable
data class DoctorReport(
    val finished: String,
    val millis: Long,
    /** `owner` (the Doctor page) or `schedule` (after the daily full scan). */
    val trigger: String,
    /** Every document of the vault: the filed ones, the inbox and the trash. */
    val documents: Int,
    val filed: Int = 0,
    val inbox: Int = 0,
    val trash: Int = 0,
    val folderNotes: Int,
    /** False without a readable policies.yaml: tiers were not checked. */
    val tiers: Boolean,
    val problems: Int,
    val notices: Int,
    /** Problems first, then notices; each kind's findings by path. */
    val kinds: List<DoctorKind>,
    /** What chiro repairs itself at its next sync. */
    val repairs: List<String> = emptyList(),
    /** Duplicates the owner keeps on purpose. */
    val kept: List<DoctorFinding> = emptyList(),
    /** PDFs whose hidden content the owner ignores. */
    val ignored: List<DoctorFinding> = emptyList(),
) {
    /** What the page asks the owner about: every problem, and the PDFs with hidden content that is not marked. */
    val open: Int get() = kinds.filter { !it.notice || it.code == FLAGS_MISSING }.sumOf { it.findings.size }
}

/** The kind of the PDFs with hidden content that is not marked, as a report names it. */
private val FLAGS_MISSING =
    Problem.Code.FLAGS_MISSING.name
        .lowercase()

/** A check that runs now. */
@Serializable
data class DoctorRunning(
    val trigger: String,
    val started: String,
    /** `queued`, `structure`, `schemas`, `numbers` or `pdfs`. */
    val step: String,
    val done: Int = 0,
    val total: Int = 0,
    val cancelling: Boolean = false,
)

/** What the Doctor page shows: the check that runs, the last one, and why the last attempt failed. */
@Serializable
data class DoctorState(
    val running: DoctorRunning? = null,
    val last: DoctorReport? = null,
    val failed: String? = null,
    /** Whether the server checks once a day after its full scan. */
    val scheduled: Boolean = false,
)

/**
 * The server's `chiro doctor`: one check at a time on a thread of its own at low
 * priority, cancellable, on the snapshot the server already holds (its hashes come from its scans;
 * the daily full scan catches damage). What it learns of PDFs is kept by their bytes, so a later
 * check opens only new or changed ones. The last report waits in `.chiro/doctor/report.json`, a
 * cache: deleting it costs one check. Once a day, after the full scan and once the other background
 * work rests, it checks on its own and pushes problems the check before did not have.
 */
class DoctorRuns(
    private val vault: VaultService,
    private val notifier: Notifier? = null,
    /** Whether other heavy work runs now (OCR, PII, the injection classifier, jobs): a scheduled check waits. */
    private val busy: () -> Boolean = { false },
    private val clock: Clock = Clock.systemUTC(),
    /** The duplicates the owner keeps on purpose. */
    val kept: KeptDuplicates = KeptDuplicates.of(vault.vault),
) : AutoCloseable {
    private val dir = vault.vault.resolve(CacheDir.NAME).resolve("doctor")
    private val reportFile = dir.resolve("report.json")
    private val verdictsFile = dir.resolve("pdfs.json")
    private val log = LoggerFactory.getLogger("chiro.doctor")
    private val executor =
        Executors.newSingleThreadExecutor {
            Thread(it, "chiro-doctor").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null
    private val current = AtomicReference<Run?>(null)

    @Volatile
    private var last: DoctorReport? = load()

    @Volatile
    private var failure: String? = null

    /** The full scan after which the owner cancelled the scheduled check: it waits for the next one. */
    @Volatile
    private var skipScan: Instant? = null

    private class Run(
        val trigger: String,
        val started: Instant,
    ) {
        @Volatile
        var progress = Doctor.Progress("queued")

        @Volatile
        var cancel = false

        /** Something changed while it ran: it checks once more before it ends. */
        var again = false
    }

    fun state(): DoctorState {
        val run = current.get()
        return DoctorState(
            running =
                run?.let {
                    DoctorRunning(
                        it.trigger,
                        it.started.toString(),
                        it.progress.step,
                        it.progress.done,
                        it.progress.total,
                        it.cancel,
                    )
                },
            last = last,
            failed = failure,
            scheduled = scheduler != null,
        )
    }

    fun last(): DoctorReport? = last

    /** Starts a check by [trigger]; false when one runs already. */
    fun start(trigger: String = OWNER): Boolean {
        val run = Run(trigger, clock.instant())
        if (!current.compareAndSet(null, run)) return false
        try {
            executor.execute { work(run) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            current.set(null)
            return false
        }
        return true
    }

    /** Checks after a change of the owner's: a check that runs already may have missed it and goes round again. */
    fun recheck() {
        synchronized(current) {
            current.get()?.let {
                it.again = true
                return
            }
        }
        start(OWNER)
    }

    /** Whether [run] is done; false when it has to check once more. */
    private fun done(run: Run): Boolean =
        synchronized(current) {
            val again = run.again && !run.cancel
            run.again = false
            if (!again) current.set(null)
            !again
        }

    /** Asks the running check to stop; false when none runs. A cancelled scheduled check waits for the next full scan. */
    fun cancel(): Boolean {
        val run = current.get() ?: return false
        run.cancel = true
        if (run.trigger == SCHEDULE) skipScan = vault.lastFullScan
        return true
    }

    /** Checks every [every] whether the daily check is [due], and starts it. */
    fun schedule(every: Duration = Duration.ofMinutes(15)) {
        if (scheduler != null) return
        scheduler =
            Executors
                .newSingleThreadScheduledExecutor { Thread(it, "chiro-doctor-schedule").apply { isDaemon = true } }
                .also {
                    it.scheduleWithFixedDelay({
                        try {
                            if (due()) start(SCHEDULE)
                        } catch (e: Exception) {
                            log.warn("doctor schedule", e)
                        }
                    }, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS)
                }
    }

    /**
     * Whether the scheduled check should run now: a full scan finished after the last check, no
     * check runs, the owner did not cancel the one after this full scan, and nothing heavy runs.
     */
    internal fun due(): Boolean {
        val scan = vault.lastFullScan ?: return false
        if (current.get() != null) return false
        skipScan?.let { if (!scan.isAfter(it)) return false }
        val previous = last
        if (previous != null && !Instant.parse(previous.finished).isBefore(scan)) return false
        return !busy()
    }

    private fun work(run: Run) {
        try {
            do check(run) while (!done(run))
        } catch (e: Throwable) {
            // Not even an Error leaves a check that never ends behind.
            current.set(null)
            throw e
        }
    }

    private fun check(run: Run) {
        try {
            val snapshot = vault.snapshot ?: vault.sync().let { vault.snapshot!! }
            val policies = runCatching { Policies.of(snapshot) }.getOrNull()
            CacheDir.ensure(vault.vault.resolve(CacheDir.NAME))
            val result =
                Doctor(
                    vault.vault,
                    snapshot,
                    policies,
                    pdfs = true,
                    verdicts = PdfFlags.Verdicts(verdictsFile),
                    cancelled = { run.cancel },
                    progress = { run.progress = it },
                    clock = clock,
                    keyPin = vault.keyPin,
                    kept = kept,
                ).check()
            val previous = last
            val report = report(result, snapshot, policies, run.trigger)
            save(report)
            last = report
            failure = null
            log.info(
                "doctor ({}): {} problem(s), {} notice(s) in {} ms",
                run.trigger,
                report.problems,
                report.notices,
                report.millis,
            )
            if (run.trigger == SCHEDULE) push(previous, report)
        } catch (_: CancellationException) {
            log.info("doctor ({}): cancelled", run.trigger)
        } catch (e: Exception) {
            log.warn("doctor ({}) failed", run.trigger, e)
            failure = e.message ?: e.javaClass.simpleName
        }
    }

    /** Problems this check found that the one before did not: by kind and count, never a path. */
    private fun push(
        previous: DoctorReport?,
        report: DoctorReport,
    ) {
        val notifier = notifier ?: return
        val known =
            previous
                ?.kinds
                .orEmpty()
                .filter { !it.notice }
                .flatMap { k ->
                    k.findings.map { k.code to it.path }
                }.toSet()
        val fresh =
            report.kinds
                .filter { !it.notice }
                .map { k -> k to k.findings.count { (k.code to it.path) !in known } }
                .filter { it.second > 0 }
        if (fresh.isEmpty()) return
        val count = fresh.sumOf { it.second }
        notifier.notice(
            "chiro doctor: $count new problem${if (count == 1) "" else "s"}",
            fresh.joinToString(", ") { (k, n) -> "${k.label} $n" } + ". The Doctor page in the web app lists them.",
            urgent = false,
            page = "/doctor",
        )
    }

    private fun load(): DoctorReport? =
        runCatching { if (reportFile.exists()) JSON.decodeFromString<DoctorReport>(reportFile.readText()) else null }
            .getOrNull()

    private fun save(report: DoctorReport) {
        dir.createDirectories()
        val temp = dir.resolve("report.json.tmp")
        temp.writeText(JSON.encodeToString(DoctorReport.serializer(), report))
        Files.move(temp, reportFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun close() {
        scheduler?.shutdownNow()
        current.get()?.cancel = true
        executor.shutdownNow()
    }

    companion object {
        const val OWNER = "owner"
        const val SCHEDULE = "schedule"
        private val JSON = Json { ignoreUnknownKeys = true }

        /** [result] as the page shows it: kinds with their findings, the documents they are about. */
        internal fun report(
            result: Doctor.Result,
            snapshot: VaultSnapshot,
            policies: Policies?,
            trigger: String,
            finished: Instant = Instant.now(),
        ): DoctorReport {
            val documents =
                snapshot.documents.flatMap { d -> listOfNotNull(d.path, d.notesPath).map { it to d } }.toMap()
            val resolver = policies?.let { TierResolver(it, snapshot.folderNotes) }

            val missing = result.pdfs.missing.associateBy { it.document.path }
            val zones = snapshot.documents.groupingBy { it.location.zone }.eachCount()

            fun title(document: Document) = summary(document, null).title

            fun finding(problem: Problem): DoctorFinding {
                val document = documents[problem.path]
                val plain =
                    DoctorFinding(
                        problem.path,
                        problem.message,
                        document?.meta?.id,
                        document?.let { title(it) },
                    )
                return when (problem.code) {
                    Problem.Code.HASH_MISMATCH -> {
                        plain.copy(damaged = problem.path in snapshot.rot && document?.encrypted == false)
                    }

                    Problem.Code.DUPLICATE_CONTENT -> {
                        plain.copy(
                            copies =
                                Doctor.copies(snapshot, problem.path).map {
                                    DoctorDocument(it.meta.id, it.path, title(it), snapshot.hashes[it.path])
                                },
                        )
                    }

                    Problem.Code.TIER_LOOSENING -> {
                        if (document == null || policies == null || resolver == null) return plain
                        val resolution = resolver.resolve(document)
                        val rule = resolution.ruleTier
                        val byRule = rule != null && policies.rank(rule) > policies.rank(resolution.folderTier)
                        plain.copy(
                            tier = document.meta.tier,
                            above = if (byRule) rule else resolution.folderTier,
                            byRule = byRule,
                        )
                    }

                    Problem.Code.FLAGS_MISSING -> {
                        val pdf = missing[problem.path] ?: return plain
                        plain.copy(flags = pdf.flags, found = pdf.description)
                    }

                    else -> plain
                }
            }

            fun kinds(
                found: List<Problem>,
                notice: Boolean,
            ): List<DoctorKind> =
                found.groupBy { it.code }.toSortedMap().map { (code, list) ->
                    val kind = Doctor.KINDS.getValue(code)
                    DoctorKind(
                        code.name.lowercase(),
                        kind.label,
                        notice,
                        kind.meaning,
                        kind.action,
                        list.sortedBy { it.path }.map { finding(it) },
                    )
                }
            return DoctorReport(
                finished = finished.toString(),
                millis = result.took.toMillis(),
                trigger = trigger,
                documents = snapshot.documents.size,
                filed = zones[Location.Zone.VAULT] ?: 0,
                inbox = zones[Location.Zone.INBOX] ?: 0,
                trash = zones[Location.Zone.TRASH] ?: 0,
                folderNotes = snapshot.folderNotes.size,
                tiers = policies != null,
                problems = result.problems.size,
                notices = result.notices.size,
                kinds = kinds(result.problems, notice = false) + kinds(result.notices, notice = true),
                repairs = result.repairs.map { IdentityRepair.describe(it) },
                kept = result.kept.sortedBy { it.path }.map { finding(it) },
                ignored =
                    result.pdfs.ignored.map {
                        DoctorFinding(
                            it.document.path,
                            it.description,
                            it.document.meta.id,
                            title(it.document),
                            flags = it.flags,
                            found = it.description,
                        )
                    },
            )
        }
    }
}

/** Documents with the same bytes, by id: whether they stay where they are, or the doctor asks again. */
@Serializable
data class KeepRequest(
    val documents: List<String>,
    val keep: Boolean = true,
)

/** A PDF's hidden content: whether the owner ignores it, or the doctor asks again. */
@Serializable
data class HiddenRequest(
    val document: String,
    val ignore: Boolean = true,
)

/** The Doctor page: the last check, a new one, cancelling it, and what the owner answers to its findings. */
internal fun Route.doctorRoutes(context: OwnerContext) {
    fun runs(): DoctorRuns =
        context.doctor ?: throw ApiException(HttpStatusCode.Conflict, "The doctor does not run on this chiro.")
    get("/doctor") { call.respond(runs().state()) }
    post("/doctor/run") {
        if (!runs().start(DoctorRuns.OWNER)) throw ApiException(HttpStatusCode.Conflict, "A check runs already.")
        call.respond(runs().state())
    }
    post("/doctor/cancel") {
        runs().cancel()
        call.respond(runs().state())
    }
    // Duplicates that belong in both places: remembered, and no longer listed.
    post("/doctor/keep") {
        val request = call.receive<KeepRequest>()
        val ids = request.documents.toSet()
        if (request.keep) {
            val snapshot = context.snapshot()
            val hashes = ids.map { snapshot.hashes[context.document(snapshot, it).path] }.toSet()
            if (ids.size < 2 || hashes.size != 1 || null in hashes) {
                throw ApiException(HttpStatusCode.Conflict, "These documents are not the same any more. Check again.")
            }
            runs().kept.keep(ids)
        } else {
            runs().kept.forget(ids)
        }
        runs().recheck()
        call.respond(runs().state())
    }
    // A change chiro took for damage was the owner's own: its bytes are accepted.
    post("/doctor/changes/{id}/accept") {
        val document = context.document(context.snapshot(), call.parameters["id"].orEmpty())
        if (!context.vault.acceptChange(document.meta.id!!)) {
            throw ApiException(HttpStatusCode.Conflict, "chiro has no doubt about this file any more. Check again.")
        }
        runs().recheck()
        call.respond(runs().state())
    }
    // The hidden content itself, so the owner reads it before ignoring it.
    get("/doctor/hidden/{id}") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val inspection =
            document
                .takeIf { it.path.endsWith(".pdf", ignoreCase = true) }
                ?.let { context.pdfChecks.of(context.vault.vault.resolve(it.path), snapshot.hashes[it.path]) }
                ?: throw ApiException(HttpStatusCode.Conflict, "chiro can’t read this PDF.")
        call.respond(findings(inspection))
    }
    // Hidden content that is harmless: a decision in the document's notes, for its present bytes.
    post("/doctor/hidden") {
        val request = call.receive<HiddenRequest>()
        val snapshot = context.snapshot()
        val document = context.document(snapshot, request.document)
        val verdicts = PdfFlags.Verdicts(context.vault.vault.resolve(".chiro/doctor/pdfs.json"))
        if (!verdicts.exists) throw ApiException(HttpStatusCode.Conflict, "Run a check first.")
        // A PDF the last check did not see yet is read here, whole.
        val found = withContext(Dispatchers.IO) { PdfFlags.check(context.vault.vault, snapshot, verdicts) }
        val missing = found.missing.firstOrNull { it.document.path == document.path }
        val ignored = found.ignored.firstOrNull { it.document.path == document.path }
        try {
            applying {
                when {
                    request.ignore && missing != null -> NotAnAttack.ignore(context.vault, missing)
                    !request.ignore && ignored != null -> NotAnAttack.askAgain(context.vault, ignored)
                    else -> throw ApiException(HttpStatusCode.Conflict, "This is out of date. Check again.")
                }
            }
        } catch (e: IllegalArgumentException) {
            throw ApiException(HttpStatusCode.Conflict, e.message ?: "This PDF cannot be ignored.")
        }
        runs().recheck()
        call.respond(runs().state())
    }
    // The flags the last check found missing, as one plan to review (what `chiro flags` proposes).
    post("/doctor/flags") {
        val snapshot = context.snapshot()
        val verdicts = PdfFlags.Verdicts(context.vault.vault.resolve(".chiro/doctor/pdfs.json"))
        if (!verdicts.exists) throw ApiException(HttpStatusCode.Conflict, "Run a check first.")
        val missing = withContext(Dispatchers.IO) { PdfFlags.missing(context.vault.vault, snapshot, verdicts) }
        if (missing.isEmpty()) throw ApiException(HttpStatusCode.Conflict, "No PDF needs a flag it does not have.")
        val plan = proposing { context.vault.propose(missing.map { it.op() }, by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
}
