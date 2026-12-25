package chiro.core.push

import chiro.core.approval.ApprovalRequest
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPrivateKeySpec
import java.time.Duration
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebPushTest {
    private class Push(
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /** A push service, and a browser that subscribed with it. */
    private val pushes = LinkedBlockingQueue<Push>()
    private val answers = ArrayDeque<Int>()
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
    private val browser = WebPushCrypto.keyPair()
    private val auth = ByteArray(16) { it.toByte() }

    private val root = createTempDirectory("chiro-push")
    private val passkeys =
        Passkeys(root).also { it.add(Passkey("passkey-one", "Laptop", "", created = "2026-01-02T03:04:05Z")) }
    private val devices = PushDevices(root, passkeys, service = { true })
    private val said = LinkedBlockingQueue<String>()
    private val notifier = WebPushNotifier(devices, log = { said += it }, pauses = List(2) { Duration.ofMillis(5) })

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        root.toFile().deleteRecursively()
    }

    private fun subscribe(name: String = "Chrome on Android") =
        devices.add(
            name,
            "http://127.0.0.1:${server.address.port}/$name".replace(" ", "-"),
            WebPushCrypto.encode(WebPushCrypto.point(browser.public as ECPublicKey)),
            WebPushCrypto.encode(auth),
            "passkey-one",
        )

    private fun next(): Push = assertNotNull(pushes.poll(5, TimeUnit.SECONDS), "a push arrives")

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** What the browser reads, written from RFC 8291's receiving side. */
    private fun read(push: Push): Map<String, String> {
        val salt = push.body.copyOfRange(0, 16)
        val sender = push.body.copyOfRange(21, 86)
        val shared =
            KeyAgreement.getInstance("ECDH").run {
                init(browser.private)
                doPhase(WebPushCrypto.publicKey(sender), true)
                generateSecret()
            }
        val info = "WebPush: info\u0000".toByteArray() + WebPushCrypto.point(browser.public as ECPublicKey) + sender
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

    private fun request() =
        ApprovalRequest(
            id = "01J00000000000000000000000",
            client = "desk",
            clientName = "Schreibtisch für zwei",
            tokenSha256 = null,
            doc = "01J00000000000000000000001",
            tier = "ask",
            reasons = listOf("tier ask"),
            payloadSha256 = "",
            created = Instant.now().toString(),
            expires = Instant.now().plusSeconds(3600).toString(),
            keySha256 = "",
        )

    @Test
    fun `a message is encrypted as the standard's own example`() {
        // RFC 8291, appendix A.
        val point = "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"
        val public = WebPushCrypto.publicKey(WebPushCrypto.decode(point))
        val number = BigInteger(1, WebPushCrypto.decode("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"))
        val private = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(number, public.params))
        val sealed =
            WebPushCrypto.encrypt(
                "When I grow up, I want to be a watermelon".toByteArray(),
                WebPushCrypto.decode(
                    "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
                ),
                WebPushCrypto.decode("BTBZMqHH6r4Tts7J_aSIgg"),
                KeyPair(public, private),
                WebPushCrypto.decode("DGv6ra1nlYgDCS1FRnbzlw"),
            )
        assertEquals(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK" +
                "6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
            WebPushCrypto.encode(sealed),
        )
    }

    @Test
    fun `an approval reaches the browser, says who and why, and opens its page`() {
        subscribe()
        notifier.approvalWaiting(request(), "https://chiro.example.test/approvals/01J00000000000000000000000?key=once")
        val push = next()
        val message = read(push)
        assertEquals("Approval waiting", message["title"])
        assertEquals(
            "Schreibtisch für zwei asks for a document at tier ask. Tap to see exactly what it would get.",
            message["body"],
        )
        assertEquals("/approvals/01J00000000000000000000000?key=once", message["page"])
        assertEquals("high", push.headers["urgency"])
        assertEquals("aes128gcm", push.headers["content-encoding"])
        assertTrue(push.headers["ttl"]!!.toInt() in 3500..3600)

        // Signed with the key the browser subscribed with, for this push service, and naming no server.
        val (token, key) =
            Regex("vapid t=(\\S+), k=(\\S+)").matchEntire(push.headers["authorization"]!!)!!.destructured
        assertEquals(devices.publicKey, key)
        val (head, claims, signature) = token.split(".")
        val valid =
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(WebPushCrypto.publicKey(WebPushCrypto.decode(key)))
                update("$head.$claims".toByteArray())
                verify(WebPushCrypto.decode(signature))
            }
        assertTrue(valid)
        val said = Json.parseToJsonElement(WebPushCrypto.decode(claims).decodeToString()).jsonObject
        assertEquals("http://127.0.0.1:${server.address.port}", said["aud"]!!.jsonPrimitive.content)
        assertFalse("example.test" in said.toString())
    }

    @Test
    fun `a notice opens the page it names and is titled without chiro's name`() {
        subscribe()
        notifier.notice("chiro: backup to disk failed", "The backup failed.", urgent = false, page = "/backups")
        val push = next()
        val message = read(push)
        assertEquals("Backup to disk failed", message["title"])
        assertEquals("/backups", message["page"])
        assertEquals("normal", push.headers["urgency"])
    }

    @Test
    fun `a push service that is busy is asked again, one that refuses is not`() {
        subscribe()
        answers += listOf(503, 201)
        notifier.notice("chiro: inbox", "One.", urgent = false)
        next()
        next()
        answers += 403
        notifier.notice("chiro: inbox", "Two.", urgent = false)
        next()
        assertNull(pushes.poll(200, TimeUnit.MILLISECONDS))
        assertEquals(
            listOf("127.0.0.1 answered HTTP 503", "127.0.0.1 answered HTTP 403"),
            said.map { it.substringAfter(": ") },
        )
    }

    @Test
    fun `a browser that takes none any more stays listed, and the others are told`() {
        val gone = subscribe("Firefox on Linux")
        answers += 410
        assertNotNull(notifier.test(gone, "chiro"))
        assertTrue(pushes.isNotEmpty())
        pushes.clear()
        assertFalse(notifier.on)
        assertNotNull(devices.all().single().ended)

        // Turned on again there, with a new address: one row, not two.
        devices.add("Firefox on Linux", "http://127.0.0.1:1/new", gone.p256dh, gone.auth, gone.passkey)
        assertNull(devices.all().single().ended)

        val phone = subscribe()
        subscribe("Edge on Windows")
        devices.remove(devices.all().first().id)
        answers += 404
        notifier.test(phone, "chiro")
        next()
        assertEquals("Pushes to Chrome on Android ended", read(next())["title"])
    }

    @Test
    fun `pushes end with the passkey that turned them on`() {
        subscribe()
        assertTrue(notifier.on)
        passkeys.remove("passkey-one")
        assertFalse(notifier.on)
        assertEquals(emptyList(), devices.all())
    }

    @Test
    fun `chiro sends to push services alone, and to usable keys`() {
        for (known in listOf(
            "https://fcm.googleapis.com/fcm/send/abc",
            "https://updates.push.services.mozilla.com/wpush/v2/abc",
            "https://web.push.apple.com/abc",
            "https://wns2-am3p.notify.windows.com/w/?token=abc",
        )) {
            assertTrue(PushDevices.isPushService(URI(known)), known)
        }
        for (other in listOf(
            "http://fcm.googleapis.com/fcm/send/abc",
            "https://fcm.googleapis.com:8443/abc",
            "https://fcm.googleapis.com.example.test/abc",
            "https://owner@fcm.googleapis.com/abc",
            "https://push.apple.com.example.test/abc",
            "https://192.0.2.1/abc",
        )) {
            assertFalse(PushDevices.isPushService(URI(other)), other)
        }
        val off = WebPushCrypto.encode(byteArrayOf(4) + ByteArray(64) { 1 })
        for ((key, secret) in listOf(off to auth, devices.publicKey to ByteArray(3), "?" to auth)) {
            assertFailsWith<IllegalArgumentException> {
                devices.add("x", "https://push.example.test/", key, WebPushCrypto.encode(secret), "passkey-one")
            }
        }
    }

    @Test
    fun `the key is made once and read by chiro's user alone`() {
        val key = devices.publicKey
        subscribe()
        assertEquals(key, PushDevices(root, passkeys).publicKey)
        val mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("push.json")))
        assertEquals("rw-------", mode)
    }

    @Test
    fun `a damaged list stops nothing, and pushes can be turned on again`() {
        subscribe()
        Files.writeString(root.resolve("push.json"), "{")
        assertFalse(notifier.on)
        notifier.notice("chiro: inbox", "One.", urgent = false)
        subscribe()
        assertTrue(notifier.on)
    }
}
