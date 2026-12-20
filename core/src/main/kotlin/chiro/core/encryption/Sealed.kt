package chiro.core.encryption

import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultSnapshot
import java.time.LocalDate
import kotlin.io.path.readText

/**
 * Where the vault's documents stand with encryption: who is in the last tier, who of them is
 * still plain, and who is encrypted though nothing but the encryption keeps it there. Both kinds
 * of mismatch are safe (a plain document of the last tier is as protected as it was before
 * encryption came, an encrypted one stays in the last tier), and one plan of the owner settles
 * them.
 */
class Sealed(
    /** Filed documents whose folders, rules and own `tier` put them in the last tier. */
    val last: List<Document>,
    /** Those of [last] that are not encrypted. */
    val plain: List<Document>,
    /** Filed documents that are encrypted, though only the encryption keeps them in the last tier. */
    val outside: List<Document>,
    /** Every encrypted document, the inbox and the trash included. */
    val encrypted: List<Document>,
) {
    companion object {
        fun of(
            snapshot: VaultSnapshot,
            policies: Policies,
            today: LocalDate = LocalDate.now(),
        ): Sealed {
            val resolver = TierResolver(policies, snapshot.folderNotes, today)
            val filed = snapshot.documents.filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
            val (last, other) = filed.partition { resolver.resolve(it).wanted == policies.serverOnly }
            return Sealed(
                last = last,
                plain = last.filter { !it.encrypted },
                outside = other.filter { it.encrypted },
                encrypted = snapshot.documents.filter { it.encrypted },
            )
        }

        /**
         * What `chiro doctor` says of encryption: an `encryption.yaml` chiro cannot read, encrypted
         * documents without one, a document marked encrypted whose file is no age file, and, as
         * notices, the two mismatches of [Sealed].
         */
        fun problems(
            snapshot: VaultSnapshot,
            policies: Policies?,
        ): List<Problem> {
            val found = mutableListOf<Problem>()
            val file = Encryption.path(snapshot)
            val settings = file?.let { runCatching { Encryption.parse(snapshot.root.resolve(it).readText()) } }
            settings?.exceptionOrNull()?.let {
                found +=
                    Problem(
                        Problem.Code.ENCRYPTION_KEY,
                        file,
                        "${it.message}; until it is right nothing more is encrypted and no passkey unlocks",
                    )
            }
            val encrypted = snapshot.documents.filter { it.encrypted }
            if (file == null && encrypted.isNotEmpty()) {
                val folder =
                    snapshot.systemFiles
                        .firstOrNull {
                            it.endsWith(
                                "/policies.yaml",
                            )
                        }?.substringBeforeLast('/')
                found +=
                    Problem(
                        Problem.Code.ENCRYPTION_KEY,
                        listOfNotNull(folder, Encryption.FILE).joinToString("/"),
                        "${encrypted.size} document(s) are encrypted, but the vault has no ${Encryption.FILE}: only " +
                            "the recovery key opens them, no passkey",
                    )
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
                if (settings?.isSuccess == true) {
                    found +=
                        sealed.plain.map {
                            Problem(Problem.Code.NOT_ENCRYPTED, it.path, "is in $last and not encrypted")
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
