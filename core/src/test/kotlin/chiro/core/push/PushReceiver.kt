package chiro.core.push

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.security.interfaces.ECPublicKey
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** A push service, and a browser that subscribed with it and reads what arrives. */
class PushReceiver : AutoCloseable {
    class Push(
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    val pushes = LinkedBlockingQueue<Push>()

    /** What the push service answers next; 201 once it is empty. */
    val answers = ArrayDeque<Int>()
    val auth = ByteArray(16) { it.toByte() }
    private val keys = WebPushCrypto.keyPair()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                pushes +=
                    Push(
                        ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                        ex.requestBody.readAllBytes(),
                    )
                ex.sendResponseHeaders(synchronized(answers) { answers.removeFirstOrNull() } ?: 201, -1)
                ex.close()
            }
            start()
        }
    val port: Int get() = server.address.port

    override fun close() = server.stop(0)

    fun subscribe(
        devices: PushDevices,
        name: String,
        passkey: String,
    ): PushDevice =
        devices.add(
            name,
            "http://127.0.0.1:$port/$name".replace(" ", "-"),
            WebPushCrypto.encode(WebPushCrypto.point(keys.public as ECPublicKey)),
            WebPushCrypto.encode(auth),
            passkey,
        )

    fun next(): Push = assertNotNull(pushes.poll(5, TimeUnit.SECONDS), "a push arrives")

    /** What the browser reads, written from RFC 8291's receiving side. */
    fun read(push: Push): Map<String, String> {
        val salt = push.body.copyOfRange(0, 16)
        val sender = push.body.copyOfRange(21, 86)
        val shared =
            KeyAgreement.getInstance("ECDH").run {
                init(keys.private)
                doPhase(WebPushCrypto.publicKey(sender), true)
                generateSecret()
            }
        val info = "WebPush: info\u0000".toByteArray() + WebPushCrypto.point(keys.public as ECPublicKey) + sender
        val prk = hmac(salt, hmac(hmac(auth, shared), info + 1))
        val key = hmac(prk, "Content-Encoding: aes128gcm\u0000".toByteArray() + 1).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce\u0000".toByteArray() + 1).copyOf(12)
        val plain =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                doFinal(push.body, 86, push.body.size - 86)
            }
        assertEquals(2, plain.last())
        return Json
            .parseToJsonElement(plain.dropLast(1).toByteArray().decodeToString())
            .jsonObject
            .mapValues { it.value.jsonPrimitive.content }
    }

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}
