package chiro.core.service

import chiro.core.encryption.KeyPin
import chiro.core.encryption.Sealed
import chiro.core.filing.FilingRules
import chiro.core.intake.Suggester
import chiro.core.plan.NameFolderNote
import chiro.core.plan.Op
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.text.PdfFlags
import chiro.core.vault.CacheDir
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.NumberGaps
import chiro.core.vault.Problem
import chiro.core.vault.SchemaCheck
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CancellationException

/**
 * What `chiro doctor` checks, for the CLI and the server's Doctor page alike:
 * the [snapshot]'s own problems, the schemas, the tiers, the cache's tag, the PDFs'
 * flags, gaps in the numbers, and the repairs chiro makes itself at its next sync. It writes
 * nothing to the vault; with [verdicts], what it learns of PDFs goes into chiro's cache.
 */
class Doctor(
    private val root: Path,
    private val snapshot: VaultSnapshot,
    /** `policies.yaml`; null when there is none, and then tiers are not checked. */
    private val policies: Policies?,
    /** Whether every PDF is checked for hidden text, JavaScript and instructions. */
    private val pdfs: Boolean = true,
    /** What earlier runs found in PDFs, by their bytes; null opens every PDF. */
    private val verdicts: PdfFlags.Verdicts? = null,
    /** Asked between steps and before each PDF; yes stops the check with a [CancellationException]. */
    private val cancelled: () -> Boolean = { false },
    /** Hears where the check stands. */
    private val progress: (Progress) -> Unit = {},
    private val clock: Clock = Clock.systemUTC(),
    /** The key noted when encryption was turned on, where the caller keeps one: `encryption.yaml` is held against it. */
    private val keyPin: KeyPin? = null,
    /** The duplicates the owner keeps on purpose: they are counted, not listed. */
    private val kept: KeptDuplicates? = null,
) {
    /** Where a check stands: the step, and for the PDFs how many of how many are done. */
    @Serializable
    data class Progress(
        val step: String,
        val done: Int = 0,
        val total: Int = 0,
    )

    /** What a check found. */
    data class Result(
        /** Fail the check. */
        val problems: List<Problem>,
        /** Valid by the vault format, but worth a look. */
        val notices: List<Problem>,
        /** What chiro repairs itself at its next sync. */
        val repairs: List<Op>,
        val took: Duration,
        /** Duplicates the owner keeps on purpose; no problem and no notice. */
        val kept: List<Problem> = emptyList(),
        /** What the PDFs' check found: the flags that miss, each also a notice, and those the owner ignores. */
        val pdfs: PdfFlags.Found = PdfFlags.Found(emptyList(), emptyList()),
    )

    fun check(): Result {
        val started = clock.instant()
        progress(Progress(STEP_STRUCTURE))
        val repairs = IdentityRepair(root, snapshot, IdentityRepair.lastPathsFromJournal(snapshot)).ops()
        val named = repairs.filterIsInstance<NameFolderNote>().map { "${it.folder}/${it.from}" }.toSet()
        val leftToYou =
            snapshot.folderNotes.values
                .filter { it.lost && it.path !in named }
                .map { it.path }
                .toSet()
        val rot = snapshot.rot
        val found = mutableListOf<Problem>()
        found += snapshot.problems.map { damaged(it, rot) }.map { leftToYou(it, leftToYou) }
        stop()
        progress(Progress(STEP_SCHEMAS))
        found += SchemaCheck().problems(snapshot)
        found += listOfNotNull(CacheDir.problem(root))
        found += policies?.let { TierResolver(it, snapshot.folderNotes).problems(snapshot.documents) }.orEmpty()
        found += Sealed.problems(snapshot, policies, keyPin)
        found += filingRules()
        stop()
        progress(Progress(STEP_NUMBERS))
        found += NumberGaps.problems(root, snapshot)
        var inPdfs = PdfFlags.Found(emptyList(), emptyList())
        if (pdfs) {
            stop()
            inPdfs =
                PdfFlags.check(root, snapshot, verdicts, cancelled) { done, total ->
                    progress(Progress(STEP_PDFS, done, total))
                }
            found +=
                inPdfs.missing.map {
                    Problem(
                        Problem.Code.FLAGS_MISSING,
                        it.document.path,
                        "${it.description}; flags ${it.flags.joinToString()} missing, chiro flags adds them",
                    )
                }
        }
        val (keptOnes, open) = found.partition { it.code == Problem.Code.DUPLICATE_CONTENT && isKept(it) }
        val (notices, problems) = open.partition { isNotice(it) }
        return Result(problems, notices, repairs, Duration.between(started, clock.instant()), keptOnes, inPdfs)
    }

    /** Rules that cannot do what they say. By their place in the list: a name is the owner's own words. */
    private fun filingRules(): List<Problem> {
        val path = FilingRules.path(snapshot) ?: return emptyList()
        val rules = FilingRules.of(snapshot)
        rules.broken?.let {
            return listOf(Problem(Problem.Code.FILING_RULE, path, "chiro cannot use the filing rules: $it"))
        }
        return rules.withoutFolder(Suggester.folders(snapshot)).map { (place, rule) ->
            Problem(
                Problem.Code.FILING_RULE,
                path,
                "filing rule $place names folder ${rule.folder}, which is not there",
            )
        }
    }

    private fun isKept(problem: Problem): Boolean {
        val ids = copies(snapshot, problem.path).map { it.meta.id ?: return false }.toSet()
        return ids.size > 1 && kept?.has(ids) == true
    }

    private fun stop() {
        if (cancelled()) throw CancellationException("cancelled")
    }

    /** A hash mismatch a full scan found under the same size and time: damage, which chiro does not accept. */
    private fun damaged(
        problem: Problem,
        rot: Set<String>,
    ): Problem =
        if (problem.code == Problem.Code.HASH_MISMATCH && problem.path in rot) {
            problem.copy(
                message =
                    "${problem.message}; it changed under the same size and modification time, damage more " +
                        "likely than an edit: restore it from a backup, or touch it to accept the bytes",
            )
        } else {
            problem
        }

    /**
     * A folder note under an earlier name of its folder that the next sync does not name itself:
     * named, it would open the folder up, and its name lacks the folder's number.
     */
    private fun leftToYou(
        problem: Problem,
        notes: Set<String>,
    ): Problem =
        if (problem.code == Problem.Code.LOST_FOLDER_NOTE && problem.path in notes) {
            problem.copy(
                message =
                    "${problem.message}; chiro leaves that to you: its name lacks the folder's number, and as the " +
                        "folder's note its tier would open the folder up",
            )
        } else {
            problem
        }

    /** What a kind of finding means and what to do about it, for the Doctor page. */
    data class Kind(
        val code: Problem.Code,
        val meaning: String,
        val action: String,
    ) {
        /** "Hash mismatch": the code as the CLI prints it. */
        val label: String get() = label(code)
        val notice: Boolean get() = code in NOTICES
    }

    companion object {
        const val STEP_STRUCTURE = "structure"
        const val STEP_SCHEMAS = "schemas"
        const val STEP_NUMBERS = "numbers"
        const val STEP_PDFS = "pdfs"

        /**
         * Valid by the vault format, so they do not fail the check: Markdown notes of your own,
         * PDFs filed before chiro checked them for hidden text, ID folders pinned at the
         * default tier below a more open one, gaps in the numbers, and documents that are
         * encrypted though their tier no longer asks for it. One whose tier is encrypted and that is
         * not is a problem, not a notice: it is what encryption was turned on against.
         */
        val NOTICES =
            setOf(
                Problem.Code.NO_FRONTMATTER,
                Problem.Code.FLAGS_MISSING,
                Problem.Code.TIER_PINNED,
                Problem.Code.NUMBER_GAP,
                Problem.Code.ENCRYPTED_OUTSIDE,
            )

        /**
         * Whether [problem] is worth a look and no more. What breaks a schema in the trash is, too:
         * nothing reads those notes files again unless their document is restored.
         */
        fun isNotice(problem: Problem): Boolean =
            problem.code in NOTICES ||
                problem.code == Problem.Code.SCHEMA_VIOLATION &&
                Location.of(problem.path.substringBeforeLast('/', "")).zone == Location.Zone.TRASH

        /** The filed documents with the same bytes as the one at [path], itself included. */
        fun copies(
            snapshot: VaultSnapshot,
            path: String,
        ): List<Document> {
            val hash = snapshot.hashes[path] ?: return emptyList()
            return snapshot.documents.filter {
                it.location.zone == Location.Zone.VAULT && snapshot.hashes[it.path] == hash
            }
        }

        fun label(code: Problem.Code): String =
            code.name
                .lowercase()
                .replace('_', ' ')
                .replaceFirstChar { it.uppercase() }

        /** Every kind of finding, with what it means and what to do. */
        val KINDS: Map<Problem.Code, Kind> =
            listOf(
                Kind(
                    Problem.Code.FOLDER_NAME,
                    "A folder's name does not fit Johnny.Decimal where it is: an area is `10-19 Name` at " +
                        "the top, a category `11 Name` in its area, an ID `11.01 Name` in its category.",
                    "Rename the folder on the share so its number fits where it is, or move it where it belongs.",
                ),
                Kind(
                    Problem.Code.OUTSIDE_ID,
                    "A document lies outside an ID folder: in an area or a category itself, or deeper than an ID " +
                        "folder. chiro files documents into ID folders only.",
                    "Open the document and move it into an ID folder.",
                ),
                Kind(
                    Problem.Code.NAME_NOT_NFC,
                    "A name is not in Unicode NFC. It looks the same, but some disks, sync tools and mirrors see a " +
                        "different name.",
                    "Rename it once; typing the name again is enough.",
                ),
                Kind(
                    Problem.Code.NAME_TOO_LONG,
                    "A file name is longer than 100 characters without its extension. On a Windows mirror the full " +
                        "path may pass 260 characters.",
                    "Give the document a shorter title.",
                ),
                Kind(
                    Problem.Code.NAME_FORBIDDEN_CHARACTER,
                    "A name has a character Windows or Obsidian cannot take: one of \\ / : * ? \" < > | # ^ [ ] or a " +
                        "control character.",
                    "Rename it without that character.",
                ),
                Kind(
                    Problem.Code.NAME_CASE_COLLISION,
                    "Two names in one folder differ only in case. On Windows and macOS one hides the other.",
                    "Rename one of them.",
                ),
                Kind(
                    Problem.Code.MISSING_NOTES_FILE,
                    "A document file has no notes file beside it: it came in outside chiro, or was moved without " +
                        "its notes.",
                    "Nothing: chiro pairs it again or starts a notes file at its next sync. See the repairs below.",
                ),
                Kind(
                    Problem.Code.ORPHANED_NOTES_FILE,
                    "A notes file whose document is not beside it: the document was moved, renamed or deleted " +
                        "outside chiro.",
                    "Put the document back beside it. If chiro finds it by its hash, it pairs them itself; if " +
                        "the document is gone for good, delete the notes file.",
                ),
                Kind(
                    Problem.Code.FILE_MISMATCH,
                    "A notes file's `file` names another file than the document it belongs to.",
                    "Nothing when chiro lists it under the repairs below; otherwise correct `file` in the notes.",
                ),
                Kind(
                    Problem.Code.HASH_MISMATCH,
                    "A document's bytes no longer match the `sha256` in its notes file: it was edited outside " +
                        "chiro, or it is damaged. When the server's full scan saw it change under the same size " +
                        "and time, damage is more likely.",
                    "Damage: restore the file from a backup. Your own edit: say so on the Doctor page, or touch the " +
                        "file, and chiro takes the new bytes.",
                ),
                Kind(
                    Problem.Code.DUPLICATE_ID,
                    "Two notes files carry the same `id`, as after copying a document with its notes.",
                    "Nothing when chiro lists a new id for the copy under the repairs below.",
                ),
                Kind(
                    Problem.Code.DUPLICATE_CONTENT,
                    "Two documents have exactly the same bytes: often one document filed twice.",
                    "Compare them and trash the one you do not need, or keep both if they belong in both places: the " +
                        "doctor then no longer lists them.",
                ),
                Kind(
                    Problem.Code.BAD_FRONTMATTER,
                    "A notes file's frontmatter is not YAML chiro can read.",
                    "Correct it in a text editor or Obsidian, where the message says.",
                ),
                Kind(
                    Problem.Code.NO_FRONTMATTER,
                    "A Markdown file without chiro's frontmatter: a note of your own. Valid.",
                    "Nothing, if it is a note of yours.",
                ),
                Kind(
                    Problem.Code.TIER_LOOSENING,
                    "A `tier` tries to be more open than the folder above it allows. Tiers only tighten, so the " +
                        "stricter one counts.",
                    "Remove the `tier`, or open the folder above in its settings if it should be more open.",
                ),
                Kind(
                    Problem.Code.UNKNOWN_TIER,
                    "A `tier` names a tier that policies.yaml does not have.",
                    "Choose one of the tiers on the Policies page.",
                ),
                Kind(
                    Problem.Code.TIER_PINNED,
                    "An ID folder's note sets the default tier below a more open folder: what chiro wrote into " +
                        "new ID folders in earlier versions. It keeps the folder stricter than its category.",
                    "If you meant it, leave it. Otherwise let the folder inherit its tier in its settings.",
                ),
                Kind(
                    Problem.Code.UNEXPECTED_SYSTEM_FILE,
                    "A file in `00-09 System` that is not one of chiro's own.",
                    "Move it into an ID folder, or delete it.",
                ),
                Kind(
                    Problem.Code.MISSING_EMBED,
                    "A notes file does not embed its document (`![[file]]`). After leaving chiro, Obsidian would " +
                        "not show the document with its notes.",
                    "Add the embed line back to the notes.",
                ),
                Kind(
                    Problem.Code.PROPERTY_NOT_OBSIDIAN,
                    "A property Obsidian cannot show, such as a nested map or a list of maps.",
                    "Make it a value or a list of values.",
                ),
                Kind(
                    Problem.Code.FLAGS_MISSING,
                    "A PDF whose check finds hidden text, JavaScript or instructions to a model that its `flags` do " +
                        "not say yet: filed before chiro checked for them, or changed since. Until it " +
                        "has them, clients get it like any other document.",
                    "Ignore what is harmless. Mark the rest: one plan, which you review, puts them in quarantine, " +
                        "and AI clients then need your approval to read them.",
                ),
                Kind(
                    Problem.Code.SCHEMA_VIOLATION,
                    "Frontmatter or a file in `00-09 System/01` breaks the vault format's schema: a value of the " +
                        "wrong kind, a date that is not a date.",
                    "Correct the value the message names.",
                ),
                Kind(
                    Problem.Code.MISSING_CACHEDIR_TAG,
                    "`.chiro/` has no valid CACHEDIR.TAG, so backup tools take chiro's cache too.",
                    "Nothing: the server writes it when it starts, and so does every chiro command that syncs.",
                ),
                Kind(
                    Problem.Code.LOST_FOLDER_NOTE,
                    "A folder note under an earlier name of its folder: the folder was renamed outside chiro. Its " +
                        "tier only tightens until the note has the folder's name again.",
                    "Nothing when chiro lists it under the repairs below. Otherwise rename the note after its " +
                        "folder yourself, or delete it.",
                ),
                Kind(
                    Problem.Code.FILING_RULE,
                    "A rule in `filing.yaml` files into a folder that is not there, or chiro cannot read the file. " +
                        "Such a rule leaves the folder open. Until it is put right, chiro sends no document it " +
                        "fits to the cloud classifier, and none at all when it cannot read the file.",
                    "Pick another folder for the rule under Inbox → Filing rules, or delete it. A file chiro " +
                        "cannot read has to be corrected as text; the message names the place.",
                ),
                Kind(
                    Problem.Code.NUMBER_GAP,
                    "Numbers below the highest one in a category or an area that no folder has: a folder was " +
                        "deleted or moved, or the number was never used. Johnny.Decimal allows that. Numbers " +
                        "the starter structure keeps for other answers, and those below an area's x9, are left out.",
                    "Nothing. A new ID or category can take a free number: type it into New ID… or New category…. " +
                        "Close number gaps… in a category's More menu renumbers its IDs as a plan.",
                ),
                Kind(
                    Problem.Code.ENCRYPTION_KEY,
                    "`encryption.yaml`, which holds the public key documents are encrypted to and the passkeys " +
                        "that can unlock, is unreadable, missing while encryption is on, or names another public " +
                        "key than the one chiro noted outside the vault when you turned encryption on. chiro " +
                        "encrypts nothing meanwhile and refuses every plan that would file a document into a " +
                        "tier that is encrypted; the recovery key still opens every file.",
                    "Bring `encryption.yaml` back from a backup: a file that changed on its own was changed by " +
                        "something with access to the vault folder, so look at who has that. Without a backup, " +
                        "decrypt the documents with the recovery key (Encryption → Decrypt all, or the age tool), " +
                        "turn encryption off and on again.",
                ),
                Kind(
                    Problem.Code.ENCRYPTED_FILE,
                    "A notes file says its document is encrypted (`encrypted: age`), but the file beside it is no " +
                        "age file, or the notes file lacks the `plain_sha256` chiro keeps to check a decrypted file. " +
                        "Or, under `.chiro/encrypting/`, a plain file that chiro set aside while it encrypted it: a " +
                        "plan broke off and could not put it back, and the vault does not hold the document whole.",
                    "Bring the document and its notes file back from a backup. chiro treats the document as " +
                        "encrypted meanwhile: no client and no mirror gets it. A file under `.chiro/encrypting/` may " +
                        "be the only copy of its document (its name is the document's id): put it back where the " +
                        "document was, under the document's name, then delete it there.",
                ),
                Kind(
                    Problem.Code.NOT_ENCRYPTED,
                    "Encryption is on and allowed for this document's tier, and the document is not encrypted: it " +
                        "was there before encryption was turned on or allowed for the tier, or a folder's " +
                        "tier, a rule or a file put there outside chiro took it there since. In the trash: a " +
                        "document trashed from such a tier, or the earlier file of one of its documents (the " +
                        "scan OCR replaced).",
                    "Encryption → Encrypt them… makes one plan that encrypts every such document, the trash " +
                        "included. Until then it is plain on the server, in its backups and to whoever has the " +
                        "vault folder.",
                ),
                Kind(
                    Problem.Code.ENCRYPTED_OUTSIDE,
                    "This document is encrypted, though its folders, the rules and its own `tier` put it in a tier " +
                        "that is not encrypted. It counts as the last tier as long as it is encrypted.",
                    "Encryption → Fix this… makes a plan that decrypts it, which needs your passkey or recovery key " +
                        "in the browser. Or leave it: nothing is released.",
                ),
            ).associateBy { it.code }
    }
}
