package chiro.core.encryption

import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import kotlin.io.path.readText

/**
 * One passkey that can unlock the vault's key: the key, encrypted in the browser with a secret
 * only that passkey gives (the WebAuthn PRF extension). The server keeps it and cannot open it.
 */
data class PasskeyWrap(
    /** The passkey's credential id, base64url. */
    val credential: String,
    val name: String,
    /** The host the passkey belongs to (its RP ID): it unlocks only there. */
    val rp: String,
    val added: String,
    /** The AES-GCM nonce, base64url. */
    val nonce: String,
    /** The wrapped key, base64url. */
    val wrapped: String,
)

/**
 * `encryption.yaml` in `00-09 System/01 …`: that the documents of the tiers that allow it are encrypted, to
 * which public key, and the passkeys that can unlock the private one. The file being there is the
 * switch. It holds nothing secret: the private key is only in the owner's recovery key and,
 * wrapped, in [passkeys].
 */
data class Encryption(
    /** The age recipient (`age1…`) every encrypted document is encrypted to. */
    val recipient: String,
    val created: String,
    /** What a passkey is asked with to give its secret, base64url, 32 bytes; the same for every passkey. */
    val prfSalt: String,
    val passkeys: List<PasskeyWrap> = emptyList(),
) {
    fun yaml(): String =
        buildString {
            append("chiro: 0\n")
            append("recipient: ${FrontmatterWriter.scalar(recipient)}\n")
            append("created: ${quoted(created)}\n")
            append("prf_salt: ${quoted(prfSalt)}\n")
            if (passkeys.isEmpty()) {
                append("passkeys: []\n")
            } else {
                append("passkeys:\n")
                for (p in passkeys) {
                    append("  - credential: ${quoted(p.credential)}\n")
                    append("    name: ${quoted(p.name)}\n")
                    append("    rp: ${quoted(p.rp)}\n")
                    append("    added: ${quoted(p.added)}\n")
                    append("    nonce: ${quoted(p.nonce)}\n")
                    append("    wrapped: ${quoted(p.wrapped)}\n")
                }
            }
        }

    companion object {
        const val FILE = "encryption.yaml"

        /** An age X25519 recipient: `age1` and 58 characters of bech32. */
        val RECIPIENT = Regex("age1[02-9ac-hj-np-z]{58}")

        /** 32 bytes as base64url without padding. */
        private val SALT = Regex("[A-Za-z0-9_-]{43}")
        private val BASE64URL = Regex("[A-Za-z0-9_-]+")

        /** The 12 bytes of an AES-GCM nonce as base64url without padding. */
        val NONCE = Regex("[A-Za-z0-9_-]{16}")

        private fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /** Throws [IllegalArgumentException], saying what is wrong, for a file chiro did not write so. */
        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): Encryption {
            val root =
                runCatching { Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?> }
                    .getOrNull()
                    ?: throw IllegalArgumentException("$FILE is not a YAML map")
            require((root["chiro"] as? Number)?.toInt() == 0) { "$FILE has no `chiro: 0`" }
            val recipient = root["recipient"] as? String ?: throw IllegalArgumentException("$FILE has no recipient")
            require(RECIPIENT.matches(recipient)) { "$FILE: recipient is not an age public key (age1…)" }
            val salt = root["prf_salt"] as? String ?: throw IllegalArgumentException("$FILE has no prf_salt")
            require(SALT.matches(salt)) { "$FILE: prf_salt is not 32 bytes in base64url" }
            val created =
                root["created"]?.toString()?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("$FILE has no created")
            val passkeys =
                (root["passkeys"] as? List<*> ?: emptyList<Any?>()).map { entry ->
                    val map =
                        entry as? Map<String, Any?> ?: throw IllegalArgumentException("$FILE: a passkey is no map")

                    fun text(key: String) =
                        map[key]?.toString()?.takeIf { it.isNotEmpty() }
                            ?: throw IllegalArgumentException("$FILE: a passkey has no $key")

                    fun bytes(key: String) =
                        text(key).also { require(BASE64URL.matches(it)) { "$FILE: a passkey's $key is not base64url" } }
                    PasskeyWrap(
                        credential = bytes("credential"),
                        name = text("name"),
                        rp = text("rp"),
                        added = text("added"),
                        nonce =
                            bytes("nonce").also {
                                require(NONCE.matches(it)) { "$FILE: a passkey's nonce is not 12 bytes in base64url" }
                            },
                        wrapped = bytes("wrapped"),
                    )
                }
            return Encryption(recipient, created, salt, passkeys)
        }

        /** Vault-relative path of the vault's `encryption.yaml`; null when it has none. */
        fun path(snapshot: VaultSnapshot): String? =
            snapshot.systemFiles.firstOrNull { it.count { c -> c == '/' } == 2 && it.endsWith("/$FILE") }

        /**
         * The vault's encryption settings; null when it has no `encryption.yaml` (encryption is off),
         * and also when the file cannot be read: then nothing more is encrypted, what is encrypted
         * stays so, and `chiro doctor` says what is wrong with the file.
         */
        fun of(snapshot: VaultSnapshot): Encryption? =
            path(snapshot)?.let { runCatching { parse(snapshot.root.resolve(it).readText()) }.getOrNull() }
    }
}
