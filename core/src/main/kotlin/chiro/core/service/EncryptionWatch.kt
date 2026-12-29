package chiro.core.service

import chiro.core.encryption.Encryption
import chiro.core.encryption.EncryptionState
import chiro.core.encryption.KeyPin
import chiro.core.vault.VaultSnapshot
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tells the owner when chiro notes an encryption key it did not see turned on, or stops encrypting
 * because `encryption.yaml` is no longer what chiro turned on. Without a [keyPin] it stays silent.
 */
internal class EncryptionWatch(
    private val keyPin: KeyPin?,
) {
    private val logger = System.getLogger("chiro.vault")

    /** Who hears when chiro notes a key it did not see turned on, or stops encrypting. */
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    /** The reason chiro last told of, so that one state is told once. */
    @Volatile
    private var toldRefused: String? = null
    private var toldUnnoted = false

    /**
     * Calls [listener] with a sentence for the owner when `encryption.yaml` no longer is what
     * chiro turned on (gone, unreadable, another key), and when chiro notes the key of a vault
     * that came with encryption on. The server sends it as an urgent push.
     */
    fun onAlert(listener: (String) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    /** Looks at the encryption of [current], the vault as just read, and tells what is new since the last look. */
    fun check(current: VaultSnapshot) {
        val pin = keyPin ?: return
        val state = EncryptionState.of(current, pin)
        val told = mutableListOf<String>()
        val settings = state.settings
        // Only where someone hears of it (the server): a `chiro` command notes no key on its own.
        if (state.refused == null && settings != null && pin.read() == null && listeners.isNotEmpty()) {
            // A vault that came here with encryption on (moved, restored, or turned on by an older chiro).
            runCatching { pin.write(settings.recipient) }
                .onSuccess {
                    told +=
                        "This vault's encryption was not turned on here: chiro noted its public key, " +
                        "${EncryptionState.short(settings.recipient)}, and encrypts to it from now on. If you did " +
                        "not just move or restore the vault, check that your recovery key still unlocks."
                }.onFailure {
                    logger.log(System.Logger.Level.WARNING, "could not note the encryption key", it)
                    // Once: the doctor keeps saying it while the folder cannot be written.
                    if (!toldUnnoted) {
                        toldUnnoted = true
                        told +=
                            "Encryption is on, but chiro could not note its public key in ${pin.folder} " +
                            "(${it.message ?: it.javaClass.simpleName}). Until it can, another key put into " +
                            "${Encryption.FILE} would go unnoticed: let chiro write that folder."
                    }
                }
        }
        if (state.refused != toldRefused) {
            toldRefused = state.refused
            state.refused?.let { told += "$it." }
        }
        for (sentence in told) {
            logger.log(System.Logger.Level.WARNING, sentence)
            for (listener in listeners) runCatching { listener(sentence) }
        }
    }
}
