package chiro.core.push

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * What Web Push needs of cryptography, with the JDK alone: a message only the browser that subscribed
 * can read (RFC 8291, `aes128gcm`), so the push service in between learns nothing of it, and the
 * signature that says the message is this chiro's (RFC 8292, VAPID).
 */
internal object WebPushCrypto {
    private const val POINT = 65
    private const val RECORD = 4096
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    private val curve: ECParameterSpec =
        AlgorithmParameters
            .getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    fun decode(text: String): ByteArray = decoder.decode(text.trimEnd('='))

    fun keyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** A public key as browsers write it: the uncompressed point, 65 bytes. */
    fun point(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    /** The key at [point]; an IllegalArgumentException when it is none on P-256. */
    fun publicKey(point: ByteArray): ECPublicKey {
        require(point.size == POINT && point[0] == 4.toByte()) { "not an uncompressed P-256 point" }
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, POINT))
        val p = (curve.curve.field as java.security.spec.ECFieldFp).p
        val right = (x.pow(3) + curve.curve.a * x + curve.curve.b).mod(p)
        require(x < p && y < p && y.pow(2).mod(p) == right) { "not a point on P-256" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve)) as ECPublicKey
    }

    /** [plain] for the browser with the public key [p256dh] and the secret [auth], as one record. */
    fun encrypt(
        plain: ByteArray,
        p256dh: ByteArray,
        auth: ByteArray,
        once: KeyPair = keyPair(),
        salt: ByteArray = ByteArray(16).also(random::nextBytes),
    ): ByteArray {
        val own = point(once.public as ECPublicKey)
        val shared =
            KeyAgreement.getInstance("ECDH").run {
                init(once.private)
                doPhase(publicKey(p256dh), true)
                generateSecret()
            }
        val secret = hkdf(auth, shared, "WebPush: info\u0000".toByteArray() + p256dh + own, 32)
        val key = hkdf(salt, secret, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16)
        val nonce = hkdf(salt, secret, "Content-Encoding: nonce\u0000".toByteArray(), 12)
        val sealed =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                // The byte 2 marks the last record.
                doFinal(plain + 2)
            }
        val head =
            ByteBuffer
                .allocate(16 + 4 + 1 + POINT)
                .put(salt)
                .putInt(RECORD)
                .put(POINT.toByte())
                .put(own)
        return head.array() + sealed
    }

    /** A signed token for [claims], ES256. */
    fun token(
        claims: String,
        key: PrivateKey,
    ): String {
        val content = encode("""{"typ":"JWT","alg":"ES256"}""".toByteArray()) + "." + encode(claims.toByteArray())
        val signature =
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initSign(key)
                update(content.toByteArray())
                sign()
            }
        return "$content.${encode(signature)}"
    }

    /** HKDF-SHA-256 (RFC 5869) for at most one block of output. */
    private fun hkdf(
        salt: ByteArray,
        secret: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray = hmac(hmac(salt, secret), info + 1).copyOf(length)

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** [n] as 32 bytes, whatever its leading zeros or sign byte. */
    private fun fixed(n: BigInteger): ByteArray {
        val bytes = n.toByteArray().takeLast(32).toByteArray()
        return ByteArray(32 - bytes.size) + bytes
    }
}
