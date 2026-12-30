package chiro.core.service

import chiro.core.journal.AuditLog
import chiro.core.journal.AuditRecord
import chiro.core.journal.FilingLog
import chiro.core.journal.Journal
import chiro.core.journal.LogMarks
import chiro.core.plan.Plan
import chiro.core.plan.UndoLog
import chiro.core.plan.UndoRecord
import chiro.core.util.Ulid
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.time.Clock

/**
 * The logs a vault keeps of itself, beside `policies.yaml` in `00-09 System/01 …`: the journal, the
 * undo log and the audit log. A vault without `policies.yaml` has none yet.
 */
internal class VaultLogs(
    private val vault: Path,
    private val cacheDir: Path,
    private val clock: Clock,
) {
    private val logger = System.getLogger("chiro.vault")

    /** What the months of the undo log and of the audit log hold, so that encrypting a document reads only some. */
    private val undoMarks = LogMarks()
    private val auditMarks = LogMarks()

    /** The folder of the logs and of the owner's settings, `00-09 System/01 …`. */
    fun chiroFolder(snapshot: VaultSnapshot): Path? =
        snapshot.systemFiles
            .firstOrNull { it.endsWith("/policies.yaml") }
            ?.let { vault.resolve(it.substringBeforeLast('/')) }

    fun journal(snapshot: VaultSnapshot): Journal? =
        chiroFolder(snapshot)?.let { Journal(it.resolve("journal"), clock) }

    fun undoLog(snapshot: VaultSnapshot): UndoLog? =
        chiroFolder(snapshot)?.let {
            UndoLog(it.resolve("undo"), clock, undoMarks)
        }

    fun audit(snapshot: VaultSnapshot): AuditLog? =
        chiroFolder(snapshot)?.let {
            AuditLog(it.resolve("audit"), clock, sent = cacheDir.resolve(AuditLog.SENT), marks = auditMarks)
        }

    fun results(snapshot: VaultSnapshot): FilingLog? =
        chiroFolder(snapshot)?.let { FilingLog(it.resolve("results"), clock) }

    /**
     * The vault's own logs keep no text of the documents [sealed], which are encrypted: the undo
     * log's earlier records lose it ([UndoLog.redact]; [notesOnly] as there), and the texts chiro
     * once gave clients about them go from `audit/released/` ([AuditLog.forget]). Both logs lie
     * in the vault and in every backup of it. The audit log's records stay, and one more notes
     * for each document that its texts went, with [plan] when a plan encrypted it: for the
     * encrypted document, and for every other one a list named with it, whose text went with the
     * list. A failure is logged: the next full sync does it again.
     */
    fun forgetText(
        current: VaultSnapshot,
        sealed: Set<String>,
        notesOnly: Set<String>,
        plan: Plan? = null,
    ) {
        if (sealed.isEmpty()) return
        runCatching { undoLog(current)?.redact(sealed, notesOnly) }
            .onSuccess {
                if (it != null &&
                    it > 0
                ) {
                    logger.log(
                        System.Logger.Level.INFO,
                        "undo log: took the text of encrypted documents out of $it record(s)",
                    )
                }
            }.onFailure {
                logger.log(
                    System.Logger.Level.WARNING,
                    "undo log: the text of encrypted documents is still in it",
                    it,
                )
            }
        runCatching {
            val audit = audit(current) ?: return@runCatching
            for ((document, texts) in audit.forget(sealed)) {
                val why = if (document in sealed) AuditLog.ENCRYPTED else AuditLog.LISTED_WITH_ENCRYPTED
                audit.append(
                    AuditRecord(
                        by = plan?.by ?: VaultService.CHIRO,
                        request = Ulid.next(clock.instant()),
                        tool = AuditLog.ENCRYPTION,
                        decision = AuditLog.TEXT_REMOVED,
                        doc = document,
                        results = texts,
                        plan = plan?.id,
                        reasons = listOf(why),
                    ),
                )
            }
        }.onFailure {
            logger.log(
                System.Logger.Level.WARNING,
                "audit log: texts released of encrypted documents are still kept",
                it,
            )
        }
    }

    /**
     * [forgetText] for every encrypted document: what a broken-off write, or a log put back from
     * elsewhere, left. Every month of both logs is read for it, whatever was noted of them.
     */
    fun forgetEncrypted(current: VaultSnapshot) {
        undoMarks.clear()
        auditMarks.clear()
        val (encrypted, files) = encryptedOf(current)
        forgetText(current, encrypted, files)
    }

    /**
     * The encrypted documents of [current], and those of them that are files by their name, not
     * Markdown documents: what [UndoRecord.withoutTextOf] takes.
     */
    fun encryptedOf(current: VaultSnapshot): Pair<Set<String>, Set<String>> {
        val encrypted = current.documents.filter { it.encrypted && it.meta.id != null }
        return encrypted.mapTo(mutableSetOf()) { it.meta.id!! } to
            encrypted
                .filterNot {
                    it.plainName.endsWith(
                        ".md",
                        ignoreCase = true,
                    )
                }.mapTo(mutableSetOf()) { it.meta.id!! }
    }
}
