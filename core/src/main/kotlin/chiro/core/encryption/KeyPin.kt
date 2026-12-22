package chiro.core.encryption

import chiro.core.config.DataDir
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The public key chiro noted when the owner turned encryption on, kept outside the vault: in
 * the data folder, where the passkeys are. `encryption.yaml` lies in the vault, where a synced
 * device, a mirror or anything else with the folder can rewrite it; whoever puts a key of their
 * own there would get every document filed from then on. So chiro encrypts only to the key it
 * noted, and says so when the file names another.
 */
class KeyPin(
    private val file: Path,
) {
    /** The noted public key; null when none is noted, or the file holds anything else. */
    fun read(): String? =
        runCatching { file.takeIf { it.isRegularFile() }?.readText()?.trim() }
            .getOrNull()
            ?.takeIf { Encryption.RECIPIENT.matches(it) }

    fun write(recipient: String) {
        require(Encryption.RECIPIENT.matches(recipient)) { "not an age public key" }
        DataDir.ensure(file.parent)
        val temp = file.resolveSibling("${file.fileName}.tmp")
        temp.writeText("$recipient\n")
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun clear() {
        file.deleteIfExists()
    }

    /** The folder the key is noted in: chiro's data folder, or the vault's `.chiro/`. */
    val folder: Path get() = file.parent

    /** Whether chiro could note a key: the folder, or the nearest one above that exists, can be written. */
    fun writable(): Boolean {
        var dir: Path? = folder
        while (dir != null && !Files.exists(dir)) dir = dir.parent
        return dir != null && Files.isDirectory(dir) && Files.isWritable(dir)
    }

    /** Encryption was not turned on, because its key could not be noted. */
    class NotNoted(
        message: String,
        cause: Throwable,
    ) : IllegalStateException(message, cause)

    companion object {
        /**
         * The noted key of the instance whose vault is [vault] and whose data folder is [data];
         * for a run without a data folder it lies in the vault's `.chiro/`, which guards against
         * a swapped file only as far as that folder is out of others' reach.
         */
        fun of(
            vault: Path,
            data: Path? = DataDir.locate(),
        ) = KeyPin(DataDir.state(vault, data).resolve(DataDir.ENCRYPTION_KEY))
    }
}

/**
 * What stands of the vault's encryption: the settings of `encryption.yaml`, and why chiro
 * encrypts nothing to them, when it does not. Off is neither.
 */
class EncryptionState(
    /** The file as it reads; null when there is none or it cannot be read. */
    val settings: Encryption?,
    /**
     * Why nothing is encrypted though encryption is on: the file is gone or unreadable, or names
     * another key than the noted one. While it stands, nothing is filed into an encrypted tier.
     */
    val refused: String?,
) {
    /** The settings chiro encrypts to; null while it is off or refused. */
    val active: Encryption? get() = settings.takeIf { refused == null }

    companion object {
        /** The first and last characters of a public key: enough to tell two apart. */
        fun short(recipient: String) = recipient.take(10) + "…" + recipient.takeLast(6)

        fun of(
            snapshot: VaultSnapshot,
            pin: KeyPin?,
        ): EncryptionState {
            val file = Encryption.path(snapshot)
            val noted = pin?.read()
            if (file == null) {
                val gone =
                    noted?.let {
                        "${Encryption.FILE} is gone, though encryption is on (chiro noted its public key, " +
                            "${short(it)}, when it was turned on). Nothing is encrypted and nothing is filed " +
                            "into an encrypted tier until the file is back, from a backup"
                    }
                return EncryptionState(null, gone)
            }
            val settings =
                runCatching { Encryption.parse(snapshot.root.resolve(file).readText()) }.getOrElse {
                    return EncryptionState(
                        null,
                        "${it.message ?: "${Encryption.FILE} cannot be read"}. Nothing is encrypted and nothing " +
                            "is filed into an encrypted tier until the file is right",
                    )
                }
            if (noted != null && noted != settings.recipient) {
                return EncryptionState(
                    settings,
                    "${Encryption.FILE} names the public key ${short(settings.recipient)}, not the one chiro noted " +
                        "when encryption was turned on (${short(noted)}): someone or something changed the file. " +
                        "Nothing is encrypted and nothing is filed into an encrypted tier until the file is the one " +
                        "from before, from a backup",
                )
            }
            return EncryptionState(settings, null)
        }
    }
}
