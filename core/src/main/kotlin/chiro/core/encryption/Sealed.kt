package chiro.core.encryption

import chiro.core.plan.PlanEngine
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.Problem
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.time.LocalDate
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Where the vault's documents stand with encryption: who is in the last tier, who of them is
 * still plain, and who is encrypted though nothing but the encryption keeps it there. The trash
 * counts: a document trashed from the last tier is as much of it as it was, and so is the
 * earlier file of a document (the scan OCR replaced), which holds the same pages. A plain
 * document of the last tier is no more open to clients than before encryption came, but it is
 * not what the owner turned encryption on for: one plan of theirs settles it.
 */
class Sealed(
    /** Filed documents whose folders, rules and own `tier` put them in the last tier. */
    val last: List<Document>,
    /** What is of the last tier and not encrypted: those of [last], and [trashed]. */
    val plain: List<Document>,
    /**
     * Documents in the trash that are not encrypted and belong to the last tier: trashed from it,
     * or an earlier file of a document that is in it or encrypted.
     */
    val trashed: List<Document>,
    /** Filed documents that are encrypted, though only the encryption keeps them in the last tier. */
    val outside: List<Document>,
    /** Every encrypted document, the inbox and the trash included. */
    val encrypted: List<Document>,
    /**
     * Files in folders of the last tier that chiro has no notes file for yet, so no plan can name
     * them: a sync starts one for a file in an ID folder and encrypts it with that; one that lies
     * elsewhere waits for the owner to file it.
     */
    val unknown: List<Document> = emptyList(),
) {
    companion object {
        fun of(
            snapshot: VaultSnapshot,
            policies: Policies,
            today: LocalDate = LocalDate.now(),
        ): Sealed {
            val resolver = TierResolver(policies, snapshot.folderNotes, today)
            // A folder that is gone still counts by the note it left in the trash.
            val gone = TierResolver(policies, snapshot.folderNotesWithTrashed(), today)
            val filed = snapshot.documents.filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
            val (last, other) = filed.partition { resolver.resolve(it).wanted == policies.serverOnly }
            val byId = snapshot.documents.mapNotNull { d -> d.meta.id?.let { it to d } }.toMap()
            val trashed =
                snapshot.documents.filter {
                    it.location.zone == Location.Zone.TRASH &&
                        it.meta.id != null &&
                        !it.encrypted &&
                        belongs(it, policies, resolver, gone, byId::get)
                }
            return Sealed(
                last = last,
                plain = last.filter { !it.encrypted } + trashed,
                trashed = trashed,
                outside = other.filter { it.encrypted },
                encrypted = snapshot.documents.filter { it.encrypted },
                unknown =
                    snapshot.documents.filter {
                        it.location.zone == Location.Zone.VAULT &&
                            it.meta.id == null &&
                            !it.encrypted &&
                            resolver.resolve(it).wanted == policies.serverOnly
                    },
            )
        }

        /**
         * Whether [document] is of the last tier where it lies: filed there, by its folders, the
         * rules and its own `tier` ([filed] resolves those); or in the trash and trashed from
         * there ([gone] knows the folders that went with it).
         */
        fun inLast(
            document: Document,
            policies: Policies,
            filed: TierResolver,
            gone: TierResolver,
        ): Boolean =
            when (document.location.zone) {
                Location.Zone.VAULT -> filed.resolve(document).wanted == policies.serverOnly
                Location.Zone.TRASH ->
                    document.meta.trashedFrom?.trim('/')?.takeIf { it.isNotEmpty() }?.let {
                        gone.resolve(document.copy(location = Location.of(it))).wanted == policies.serverOnly
                    } == true
                else -> false
            }

        /**
         * Whether a document in the trash belongs encrypted: it is of the last tier itself, or it
         * is an earlier file (`replaced_by`) of a document that is of it or is encrypted.
         * [document] by its id, as the caller sees the vault.
         */
        fun belongs(
            trashed: Document,
            policies: Policies,
            filed: TierResolver,
            gone: TierResolver,
            document: (String) -> Document?,
        ): Boolean =
            inLast(trashed, policies, filed, gone) ||
                trashed.meta.raw[NotesMeta.REPLACED_BY]?.toString()?.let(document)?.let {
                    it.encrypted || inLast(it, policies, filed, gone)
                } == true

        /**
         * What `chiro doctor` says of encryption: an `encryption.yaml` chiro cannot read, encrypted
         * documents without one, a document marked encrypted whose file is no age file, a
         * document of the last tier that is not encrypted, and, as a notice, one that is
         * encrypted outside it.
         */
        fun problems(
            snapshot: VaultSnapshot,
            policies: Policies?,
            /** The key chiro noted when encryption was turned on, where the caller has one. */
            pin: KeyPin? = null,
        ): List<Problem> {
            val found = mutableListOf<Problem>()
            val file = Encryption.path(snapshot)
            val state = EncryptionState.of(snapshot, pin)
            val folder = snapshot.systemFiles.firstOrNull { it.endsWith("/policies.yaml") }?.substringBeforeLast('/')
            val wouldBe = file ?: listOfNotNull(folder, Encryption.FILE).joinToString("/")
            state.refused?.let { found += Problem(Problem.Code.ENCRYPTION_KEY, wouldBe, it) }
            // On, and no key noted where one could not be: nothing would tell a swapped file from the owner's.
            if (pin != null && state.active != null && pin.read() == null && !pin.writable()) {
                found +=
                    Problem(
                        Problem.Code.ENCRYPTION_KEY,
                        wouldBe,
                        "encryption is on, but chiro cannot note its public key in ${pin.folder}: the folder " +
                            "cannot be written. Until it can, another key put into ${Encryption.FILE} would go " +
                            "unnoticed",
                    )
            }
            val encrypted = snapshot.documents.filter { it.encrypted }
            if (file == null && state.refused == null && encrypted.isNotEmpty()) {
                found +=
                    Problem(
                        Problem.Code.ENCRYPTION_KEY,
                        wouldBe,
                        "${encrypted.size} document(s) are encrypted, but the vault has no ${Encryption.FILE}: only " +
                            "the recovery key opens them, no passkey",
                    )
            }
            // What an `encrypt` set aside and a sync could not match to a document that is whole.
            val staging = snapshot.root.resolve(PlanEngine.ENCRYPT_STAGING)
            if (staging.isDirectory()) {
                runCatching {
                    Files.walk(staging).use { files ->
                        files.filter { it.isRegularFile() }.forEach {
                            found +=
                                Problem(
                                    Problem.Code.ENCRYPTED_FILE,
                                    snapshot.root.relativize(it).joinToString("/"),
                                    "a plain file chiro set aside while it encrypted it, and the vault does not " +
                                        "hold its document whole: it may be the only copy",
                                )
                        }
                    }
                }
            }
            for (document in encrypted) {
                val notes = document.notesPath ?: document.path
                when {
                    document.kind != Document.Kind.FILE ||
                        !document.fileName.endsWith(
                            Document.AGE,
                            ignoreCase = true,
                        ) ->
                        found +=
                            Problem(
                                Problem.Code.ENCRYPTED_FILE,
                                notes,
                                "says encrypted: age, but ${document.fileName} is not an .age file",
                            )
                    document.meta.plainSha256 == null ->
                        found +=
                            Problem(
                                Problem.Code.ENCRYPTED_FILE,
                                notes,
                                "encrypted without plain_sha256, so chiro cannot check the file when it is decrypted",
                            )
                    !AgeFile.isAge(snapshot.root.resolve(document.path)) ->
                        found +=
                            Problem(
                                Problem.Code.ENCRYPTED_FILE,
                                document.path,
                                "is not an age file, though its notes file says encrypted: age",
                            )
                }
            }
            if (policies != null) {
                val sealed = of(snapshot, policies)
                val last = policies.serverOnly
                if (state.settings != null) {
                    found +=
                        sealed.last.filter { !it.encrypted }.map {
                            Problem(Problem.Code.NOT_ENCRYPTED, it.path, "is in $last and not encrypted")
                        }
                    found +=
                        sealed.unknown.map {
                            Problem(
                                Problem.Code.NOT_ENCRYPTED,
                                it.path,
                                "is in $last and not encrypted: chiro has no notes file for it yet. A sync starts " +
                                    "one for a file in an ID folder and encrypts it; file this one into an ID folder",
                            )
                        }
                    found +=
                        sealed.trashed.map {
                            Problem(
                                Problem.Code.NOT_ENCRYPTED,
                                it.path,
                                "is in the trash and not encrypted: it was in $last, or is an earlier file of a " +
                                    "document there",
                            )
                        }
                }
                found +=
                    sealed.outside.map {
                        Problem(
                            Problem.Code.ENCRYPTED_OUTSIDE,
                            it.path,
                            "is encrypted, and only that keeps it in $last: its folders, the rules and its own " +
                                "tier no longer put it there",
                        )
                    }
            }
            return found
        }
    }
}
