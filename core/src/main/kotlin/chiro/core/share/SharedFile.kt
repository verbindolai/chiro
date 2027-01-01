package chiro.core.share

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.SecureRandom
import java.text.Normalizer
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * One document, encrypted for whoever has its link. The share service hands this file out and
 * cannot read it: the key comes from the secret in the link's `#` part, which browsers do not send.
 * The recipient's browser opens it (`chiro-share/open.js` in the server's resources).
 *
 * ```
 * "CHIROSH1"  the header's length (4 bytes, big endian)  the header (JSON, readable)
 * AES-256-GCM over: the manifest's length (4 bytes)  the manifest (JSON)  the document's bytes
 * ```
 *
 * Everything before the encrypted part is authenticated with it. The key is HKDF-SHA-256 of the
 * secret, followed by PBKDF2 of the password if the owner set one, so that neither opens it alone.
 */
object SharedFile {
    /** What the service and the browser read without the key. */
    @Serializable
    data class Header(
        /** When the link ends, in seconds since 1970. */
        val expires: Long,
        val salt: String,
        val nonce: String,
        /** PBKDF2's rounds when a password is needed, else 0. */
        val rounds: Int = 0,
    )

    /** What only the recipient learns. */
    @Serializable
    data class Manifest(
        val title: String,
        val name: String,
        val type: String,
    )

    /** What one file is encrypted with; each is used once. */
    internal class Seed(
        val secret: ByteArray = random(SECRET_BYTES),
        val salt: ByteArray = random(16),
        val nonce: ByteArray = random(12),
    )

    /** Writes [content] to [out], encrypted, and returns the secret for the link. */
    fun seal(
        manifest: Manifest,
        content: InputStream,
        expires: Instant,
        password: String?,
        out: OutputStream,
    ): String = seal(manifest, content, expires, password, out, Seed())

    internal fun seal(
        manifest: Manifest,
        content: InputStream,
        expires: Instant,
        password: String?,
        out: OutputStream,
        seed: Seed,
    ): String {
        val rounds = if (password == null) 0 else ROUNDS
        val header = Header(expires.epochSecond, B64.encodeToString(seed.salt), B64.encodeToString(seed.nonce), rounds)
        val head = framed(JSON.encodeToString(Header.serializer(), header).toByteArray())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key(seed.secret, seed.salt, password, rounds), "AES"),
            GCMParameterSpec(128, seed.nonce),
        )
        cipher.updateAAD(MAGIC)
        cipher.updateAAD(head)
        out.write(MAGIC)
        out.write(head)
        val lead = framed(JSON.encodeToString(Manifest.serializer(), manifest).toByteArray())
        cipher.update(lead)?.let(out::write)
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = content.read(buffer)
            if (n < 0) break
            cipher.update(buffer, 0, n)?.let(out::write)
        }
        out.write(cipher.doFinal())
        return B64.encodeToString(seed.secret)
    }

    /** The header of [file], or null when it is no shared file. */
    fun header(file: Path): Header? {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            DataInputStream(Files.newInputStream(file)).use { input ->
                if (!input.readNBytes(MAGIC.size).contentEquals(MAGIC)) return null
                val length = input.readInt()
                if (length !in 1..MAX_HEADER) return null
                val bytes = ByteArray(length).also(input::readFully)
                JSON.decodeFromString(Header.serializer(), bytes.decodeToString())
            }
        } catch (_: EOFException) {
            null
        } catch (_: java.nio.file.NoSuchFileException) {
            null // it ended just now
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun key(
        secret: ByteArray,
        salt: ByteArray,
        password: String?,
        rounds: Int,
    ): ByteArray {
        val stretched =
            if (password == null) {
                ByteArray(0)
            } else {
                // The same password typed on another system can be other code points.
                val typed = Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray()
                SecretKeyFactory
                    .getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(PBEKeySpec(typed, salt, rounds, 256))
                    .encoded
            }
        // HKDF (RFC 5869) for one block of output.
        return hmac(hmac(salt, secret + stretched), INFO + 1)
    }

    private fun hmac(
        key: ByteArray,
        text: ByteArray,
    ): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(text)
        }

    private fun framed(bytes: ByteArray): ByteArray =
        ByteBuffer
            .allocate(4 + bytes.size)
            .putInt(bytes.size)
            .put(bytes)
            .array()

    internal fun random(bytes: Int): ByteArray = ByteArray(bytes).also { RANDOM.nextBytes(it) }

    private const val SECRET_BYTES = 32
    private const val MAX_HEADER = 4096
    private const val ROUNDS = 600_000
    private val MAGIC = "CHIROSH1".toByteArray()
    private val INFO = "chiro share v1".toByteArray()
    private val RANDOM = SecureRandom()
    internal val B64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val JSON =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
}
