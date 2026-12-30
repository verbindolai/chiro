package chiro.core.push

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.approval.why
import chiro.core.plan.Plan
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Pushes to the web app itself, in every browser the owner turned them on in: chiro hands each message
 * to the browser's push service, encrypted for that browser. What it says is what [Notifier] allows:
 * no title of a document, no text. Sends in the background, so no client waits for it.
 */
class WebPushNotifier(
    private val devices: PushDevices,
    private val log: (String) -> Unit = {},
    private val clock: Clock = Clock.systemUTC(),
    /** The pauses before a push that did not go out is tried again. */
    private val pauses: List<Duration> = listOf(Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMinutes(2)),
    /** What the owner calls the vault, before each title: two instances may push to one phone. */
    private val vaultName: () -> String? = { null },
) : Notifier {
    private class Message(
        val title: String,
        val body: String,
        val page: String,
        val urgent: Boolean = false,
        /** A push with the tag of one before takes its place. */
        val tag: String? = null,
        val life: Duration = Duration.ofHours(12),
    )

    /** How a try ended: [problem] is null when the push service took it. */
    private class Sent(
        val problem: String?,
        val again: Boolean = false,
        val ended: Boolean = false,
    )

    private class Token(
        val header: String,
        val until: Instant,
    )

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val tokens = ConcurrentHashMap<String, Token>()

    /** Whether a push would reach a browser. */
    val on: Boolean get() = devices.active().isNotEmpty()

    override fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    ) = broadcast(
        Message(
            "Approval waiting",
            "${request.clientName} ${request.why}. Tap to see exactly what it would get.",
            // The page's path and its key; the browser adds the address it knows chiro by.
            "/approvals/" + link.substringAfter("/approvals/"),
            urgent = true,
            tag = "approval-${request.id}",
            // A request that expired needs no push any more.
            life =
                Duration
                    .between(
                        clock.instant(),
                        Instant.parse(request.expires),
                    ).coerceAtLeast(Duration.ofMinutes(1)),
        ),
    )

    override fun planProposed(
        plan: Plan,
        clientName: String,
    ) = broadcast(
        Message("Plan to review", "$clientName proposes ${plan.ops.size} change(s). Tap to review.", "/plans"),
    )

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) = notice(title, message, urgent, "/")

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
        page: String,
    ) {
        // The browser says beside each push that it is chiro's.
        val own = title.removePrefix("chiro: ").replaceFirstChar { it.uppercaseChar() }
        broadcast(Message(own, message, page, urgent))
    }

    /** A test push to every browser, once each; true when a push service took one. */
    fun test(instance: String): Boolean = devices.active().map { test(it, instance) }.any { it == null }

    /** A test push to [device]; null when its push service took it, else what went wrong. */
    fun test(
        device: PushDevice,
        instance: String,
    ): String? =
        deliver(
            device,
            Message("Test push", "Pushes from $instance reach you.", "/server#pushes", urgent = true),
        ).problem

    private fun broadcast(message: Message) {
        val to =
            runCatching { devices.active() }.getOrElse {
                log("Web push: the list of browsers cannot be read (${it.javaClass.simpleName})")
                return
            }
        for (device in to) {
            Thread.ofVirtual().name("chiro-web-push").start {
                var sent = deliver(device, message)
                for (pause in pauses) {
                    if (!sent.again) break
                    Thread.sleep(pause)
                    sent = deliver(device, message)
                }
            }
        }
    }

    private fun deliver(
        device: PushDevice,
        message: Message,
    ): Sent {
        val sent = runCatching { send(device, message) }.getOrElse { Sent("failed (${it.javaClass.simpleName})") }
        sent.problem?.let { log("Web push to ${device.name}: $it") }
        if (sent.ended && devices.ended(device.id)) {
            notice(
                "chiro: pushes to ${device.name} ended",
                "The browser takes no pushes any more. Turn them on there again, under Pushes on the Server page.",
                urgent = true,
                page = "/server#pushes",
            )
        }
        return sent
    }

    private fun send(
        device: PushDevice,
        message: Message,
    ): Sent {
        val payload =
            buildJsonObject {
                put("title", listOfNotNull(vaultName(), message.title).joinToString(": ").take(100))
                put("body", message.body.take(600))
                put("page", message.page)
                message.tag?.let { put("tag", it) }
            }.toString()
        val sealed =
            WebPushCrypto.encrypt(
                payload.toByteArray(),
                WebPushCrypto.decode(device.p256dh),
                WebPushCrypto.decode(device.auth),
            )
        val uri = URI(device.endpoint)
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", authorization(uri))
                .header("Content-Encoding", "aes128gcm")
                .header("Content-Type", "application/octet-stream")
                .header("TTL", message.life.toSeconds().toString())
                // `high` wakes a phone that saves power.
                .header("Urgency", if (message.urgent) "high" else "normal")
                .POST(HttpRequest.BodyPublishers.ofByteArray(sealed))
                .build()
        val status =
            try {
                http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            } catch (e: java.io.IOException) {
                return Sent("${uri.host} is not reachable (${e.javaClass.simpleName})", again = true)
            }
        return when (status) {
            in 200..299 -> Sent(null)
            404, 410 ->
                if (Instant.parse(device.added).plus(SETTLING).isAfter(clock.instant())) {
                    Sent("its push service does not know the browser yet (HTTP $status)", again = true)
                } else {
                    Sent("the browser takes no pushes any more (HTTP $status)", ended = true)
                }
            else -> Sent("${uri.host} answered HTTP $status", again = status == 429 || status >= 500)
        }
    }

    /** Who sends, signed for one push service; kept for some hours, since Apple wants no new one each time. */
    private fun authorization(endpoint: URI): String {
        val audience = "${endpoint.scheme}://${endpoint.authority}"
        val now = clock.instant()
        tokens[audience]?.takeIf { it.until.isAfter(now) }?.let { return it.header }
        val claims =
            buildJsonObject {
                put("aud", audience)
                put("exp", now.plus(Duration.ofHours(12)).epochSecond)
                // Whom a push service may ask about the sender: the project, never this server or its owner.
                put("sub", CONTACT)
            }.toString()
        val header = "vapid t=${WebPushCrypto.token(claims, devices.privateKey)}, k=${devices.publicKey}"
        tokens[audience] = Token(header, now.plus(Duration.ofHours(6)))
        return header
    }

    private companion object {
        /** Google's push service may answer that a browser is gone in the first seconds after it subscribed. */
        val SETTLING: Duration = Duration.ofMinutes(2)
        const val CONTACT = "https://github.com/verbindolai/chiro"
    }
}
