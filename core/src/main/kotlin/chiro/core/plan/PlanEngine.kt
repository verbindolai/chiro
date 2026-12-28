package chiro.core.plan

import chiro.core.encryption.Encryption
import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.readText

/**
 * The only write path into the vault: plan, review, approve, apply. [propose] checks
 * operations against the vault and its policies and works out their effects without changing
 * anything; [apply] re-checks every file the plan touches, runs the operations, rolls back what
 * it did if one fails, and returns the journal events and the undo record.
 *
 * Each of the two is a class of its own, made anew for every plan: [Proposal] and [ApplyRun]. What
 * they do for one kind of operation is in the `Propose…` and `Apply…` files beside them.
 */
class PlanEngine(
    private val root: Path,
    snapshot: VaultSnapshot,
    policies: Policies?,
    private val clock: Clock = Clock.systemUTC(),
    /** Where "today" is, for holds and the dates written into notes files: the system's zone (`TZ`). */
    zone: ZoneId = ZoneId.systemDefault(),
    /** The vault's `encryption.yaml`; null while encryption is off. */
    encryption: Encryption? = null,
    /**
     * Why chiro encrypts nothing though encryption is on: `encryption.yaml` is gone, unreadable or
     * names another key than the one chiro noted. A plan that would file a document into a tier
     * that is encrypted is refused with it, since the document would lie there plain.
     */
    encryptionRefused: String? = null,
) {
    private val context =
        PlanContext(root, snapshot, policies, clock, zone, encryption, encryptionRefused)

    data class Applied(
        val events: List<JournalEvent>,
        val undo: UndoRecord,
        /** The documents the plan left encrypted: no log keeps their text ([UndoLog.redact]). */
        val sealed: Set<String> = emptySet(),
        /**
         * Those of [sealed] that are files by their name, not Markdown documents: what an undo
         * record that does not say so itself ([UndoRecord.notes]) takes an `edit_note` of theirs for.
         */
        val notesOnly: Set<String> = emptySet(),
    )

    fun propose(
        ops: List<Op>,
        by: String,
    ): Plan = Proposal(context, by).check(ops)

    fun apply(
        plan: Plan,
        maxAge: Duration = MAX_AGE,
    ): Applied {
        if (expired(plan, clock.instant(), maxAge)) throw ExpiredPlan(plan.id)
        changedSince(plan)?.let { throw StalePlan(it) }
        return ApplyRun(context, plan).run()
    }

    /** The first file [plan] was made against that has changed since; null when none has. */
    private fun changedSince(plan: Plan): String? {
        for ((path, hash) in plan.before) if (context.hashOrAbsent(path) != hash) return path
        return null
    }

    /** Whether [apply] would refuse [plan] because a file it was made against has changed since. */
    fun stale(plan: Plan): Boolean = changedSince(plan) != null

    /**
     * Whether the vault already is as [plan] would leave it: every operation's end state
     * holds, read from the snapshot. The document is in the trash for `trash` and out of it for
     * `restore`, in the folder for `move`, under the name for `rename`, has the values for
     * `set_metadata` and the text for `edit_note`. Any other operation, or a document chiro no
     * longer knows, makes it false: chiro cannot tell, so the plan stays for you.
     */
    fun done(plan: Plan): Boolean = plan.ops.isNotEmpty() && plan.ops.all { done(it) }

    private fun done(op: Op): Boolean {
        val doc = op.target?.let { context.byId[it] } ?: return false
        val trashed = doc.location.zone == Location.Zone.TRASH
        return when (op) {
            is Trash -> trashed
            is Restore -> !trashed
            is Move -> !trashed && doc.location.folder == op.to.trim('/')
            is Rename -> doc.fileName == nameFor(doc, op.name)
            is Encrypt -> doc.encrypted
            is Decrypt -> !doc.encrypted
            is SetMetadata ->
                op.set.all { (key, value) -> key in doc.meta.raw && doc.meta.raw[key].toJsonElement() == value } &&
                    op.unset.none { it in doc.meta.raw }
            is EditNote -> {
                val text =
                    runCatching { root.resolve(doc.notesPath ?: doc.path).readText() }.getOrNull() ?: return false
                val body = Frontmatter.parse(text)?.body ?: text
                val now = if (doc.kind == Document.Kind.MARKDOWN) body.trim() else notesSection(body).trim()
                now == op.body.trim()
            }
            else -> false
        }
    }

    companion object {
        const val ABSENT = "absent"
        const val BULK = 20

        /** Up to this many decrypted documents are each a risk by name; more are one line. */
        const val DECRYPTS_NAMED = 3

        /** What starts each of [PlanRejected.reasons]: the operation it is about, counted from 1. */
        val OPERATION = Regex("^operation \\d+: ")

        /** How long a plan waits for approval before it expires. */
        val MAX_AGE: Duration = Duration.ofHours(24)

        /** Whether [plan] was made more than [maxAge] before [now]. */
        fun expired(
            plan: Plan,
            now: Instant,
            maxAge: Duration = MAX_AGE,
        ): Boolean = Instant.parse(plan.created).plus(maxAge).isBefore(now)

        /** Where chiro keeps OCR results until a plan puts them in place. */
        const val OCR_STAGING = ".chiro/ocr"

        /** Keys a plan never writes: chiro keeps them in step itself (identity, pairing, lifecycle). */
        val IDENTITY_KEYS = setOf("chiro", "id", "file", "sha256") + NotesMeta.TRASH_KEYS + NotesMeta.ENCRYPTION_KEYS

        /** Where a plain file waits while the plan that encrypts it runs; deleted when it is through. */
        const val ENCRYPT_STAGING = ".chiro/encrypting"

        /**
         * Where the owner's browser leaves the files it decrypted for a plan:
         * `.chiro/decrypt/<plan>/<document id>`.
         */
        const val DECRYPT_STAGING = ".chiro/decrypt"

        /** The inbox's review state: you and chiro clear it when filing; clients never touch it. */
        fun isInboxKey(key: String) = key == "status" || key.startsWith(NotesMeta.SUGGESTED)
    }
}
