package chiro.server.web

import chiro.core.push.PushDevice
import chiro.core.push.PushDevices
import chiro.core.push.WebPushNotifier
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("chiro.owner")

/** The pushes to the web app: the browsers that get them, and what sends them. */
class WebPush(
    val devices: PushDevices,
    val notifier: WebPushNotifier,
) {
    fun count(): Int = devices.active().size
}

@Serializable
data class PushView(
    /** What the browser subscribes with (`applicationServerKey`), base64url. */
    val publicKey: String,
    val devices: List<PushDeviceView>,
)

/** A browser that gets pushes. Its address and keys stay on the server. */
@Serializable
data class PushDeviceView(
    val id: String,
    val name: String,
    val added: String,
    /** When its push service said it takes none any more. */
    val ended: String? = null,
)

@Serializable
data class PushRequest(
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    val confirm: Confirmation? = null,
)

/** Pushes to the owner's browsers: which get them, turning them on here, a test, and ending them. */
internal fun Route.pushRoutes(context: OwnerContext) {
    fun push(): WebPush =
        context.webPush ?: throw ApiException(HttpStatusCode.Conflict, "This chiro sends no pushes to browsers.")

    fun view(d: PushDevice) = PushDeviceView(d.id, d.name, d.added, d.ended)

    fun gone() = ApiException(HttpStatusCode.NotFound, "This browser is not on the list any more.")

    get("/push") {
        val devices = push().devices
        call.respond(PushView(devices.publicKey, devices.all().map(::view)))
    }
    // A push's link decides its request without a sign-in, so whoever holds a stolen session must not
    // get them for good: a passkey is touched first, and the pushes end when it is removed.
    post("/push") {
        val request = call.receive<PushRequest>()
        val devices = push().devices
        val passkey = confirmed(context, call, ready(context, call), request.confirm, WebAuthn.Purpose.PUSHES_ON)
        val name = shortAgent(call.request.header(HttpHeaders.UserAgent).orEmpty())
        val device = devices.add(name, request.endpoint, request.p256dh, request.auth, passkey?.id.orEmpty())
        log.info("Session {} ({}) turned on pushes to {}", call.owner.device, call.owner.name, device.name)
        context.notifier?.notice(
            "chiro: pushes to ${device.name}",
            "${device.name} gets chiro's pushes now. If you did not do this, remove it on the Server page and sign " +
                "out the browsers you do not know.",
            urgent = true,
            page = "/server#pushes",
        )
        call.respond(view(device))
    }
    post("/push/{id}/test") {
        val push = push()
        val device =
            push.devices.all().firstOrNull { it.id == call.parameters["id"] && it.ended == null } ?: throw gone()
        val instance = context.publicUrl?.substringAfter("://")?.substringBefore('/') ?: "chiro"
        withContext(Dispatchers.IO) { push.notifier.test(device, instance) }?.let {
            throw ApiException(HttpStatusCode.BadGateway, "The push did not go out: $it.")
        }
        log.info("Session {} ({}) sent a test push to {}", call.owner.device, call.owner.name, device.name)
        call.respond(Done(message = "Sent. It should arrive on ${device.name} within seconds."))
    }
    delete("/push/{id}") {
        val device = push().devices.remove(call.parameters["id"].orEmpty()) ?: throw gone()
        log.info("Session {} ({}) ended pushes to {}", call.owner.device, call.owner.name, device.name)
        call.respond(Done(message = "${device.name} gets no more pushes."))
    }
}
