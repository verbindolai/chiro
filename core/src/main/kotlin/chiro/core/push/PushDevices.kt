package chiro.core.push

import chiro.core.clients.Tokens
import chiro.core.config.DataDir
import chiro.core.owner.Passkeys
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A browser that gets chiro's pushes: its address at its push service, and the keys that encrypt for it. */
@Serializable
data class PushDevice(
    /** The start of its address's SHA-256, which the browser can work out for itself. */
    val id: String,
    /** "Chrome on Android". */
    val name: String,
    val endpoint: String,
    /** The browser's public key and its secret, base64url, as `PushSubscription` gives them. */
    val p256dh: String,
    val auth: String,
    /** The passkey that turned the pushes on: they end with it. */
    val passkey: String,
    val added: String,
    /** When its push service said the browser takes none any more; it stays listed so that the owner sees it. */
    val ended: String? = null,
)

/**
 * The browsers that get pushes, and the key chiro signs them with, in `push.json` of the data folder.
 * The key is made here, once: a browser takes pushes only from the key it subscribed with.
 */
class PushDevices(
    private val root: Path,
    private val passkeys: Passkeys,
    private val clock: Clock = Clock.systemUTC(),
    /** Whether a push may go to this address. */
    private val service: (URI) -> Boolean = ::isPushService,
) {
    @Serializable
    private data class State(
        val privateKey: String,
        val publicKey: String,
        val devices: List<PushDevice> = emptyList(),
    )

    private val file = root.resolve(DataDir.PUSH)

    /** For the browser's `applicationServerKey`; makes the key the first time. */
    val publicKey: String get() = synchronized(LOCK) { (load() ?: create()).publicKey }

    internal val privateKey: PrivateKey
        get() =
            synchronized(LOCK) {
                val bytes = WebPushCrypto.decode((load() ?: create()).privateKey)
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
            }

    /** Every device whose passkey is still enrolled, those that ended too. */
    fun all(): List<PushDevice> {
        val devices = synchronized(LOCK) { load() }?.devices.orEmpty()
        if (devices.isEmpty()) return devices
        val known = passkeys.all().map { it.id }.toSet()
        return devices.filter { it.passkey in known }
    }

    /** Those a push goes to. */
    fun active(): List<PushDevice> = all().filter { it.ended == null }

    /** Adds a browser, or renews it; an IllegalArgumentException when its address or keys are none. */
    fun add(
        name: String,
        endpoint: String,
        p256dh: String,
        auth: String,
        passkey: String,
    ): PushDevice {
        val uri = runCatching { URI(endpoint) }.getOrNull()
        require(endpoint.length <= 2000 && uri != null && service(uri)) {
            "chiro does not know this browser's push service, so it sends nothing there."
        }
        val usable =
            runCatching {
                WebPushCrypto.publicKey(WebPushCrypto.decode(p256dh))
                WebPushCrypto.decode(auth).size == 16
            }.getOrDefault(false)
        require(usable) { "The browser's keys for pushes are not usable." }
        val device = PushDevice(id(endpoint), name, endpoint, p256dh, auth, passkey, clock.instant().toString())
        synchronized(LOCK) {
            // A browser that ended and comes back has a new address: its old row goes.
            val others = all().filterNot { it.id == device.id || (it.ended != null && it.name == name) }
            require(others.size < MAX) { "$MAX browsers get pushes already. Remove one first." }
            save((load() ?: create()).copy(devices = others + device))
        }
        return device
    }

    /** Takes [id] off the list; null when it is not there. */
    fun remove(id: String): PushDevice? =
        synchronized(LOCK) {
            val state = load() ?: return null
            val device = state.devices.firstOrNull { it.id == id } ?: return null
            save(state.copy(devices = state.devices - device))
            device
        }

    /** Its push service takes nothing for [id] any more; false when that was known or it is gone. */
    internal fun ended(id: String): Boolean =
        synchronized(LOCK) {
            val state = load() ?: return false
            if (state.devices.none { it.id == id && it.ended == null }) return false
            val now = clock.instant().toString()
            save(state.copy(devices = state.devices.map { if (it.id == id) it.copy(ended = now) else it }))
            true
        }

    /** A damaged file counts as none, so that chiro starts and its pages open; pushes are then turned on again. */
    private fun load(): State? =
        if (file.exists()) {
            runCatching { JSON.decodeFromString(State.serializer(), file.readText()) }.getOrNull()
        } else {
            null
        }

    private fun create(): State {
        val pair = WebPushCrypto.keyPair()
        return State(
            WebPushCrypto.encode(pair.private.encoded),
            WebPushCrypto.encode(WebPushCrypto.point(pair.public as ECPublicKey)),
        ).also(::save)
    }

    /** Only chiro's own user reads the file: with it, someone else could send pushes in chiro's name. */
    private fun save(state: State) {
        DataDir.ensure(root)
        val temp = root.resolve(".${DataDir.PUSH}.tmp")
        temp.deleteIfExists()
        Files.createFile(temp)
        runCatching { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")) }
        temp.writeText(JSON.encodeToString(State.serializer(), state))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private const val MAX = 20
        private val LOCK = Any()
        private val JSON = Json { ignoreUnknownKeys = true }

        /** The push devices of the instance whose vault is [vault] and whose data folder is [data]. */
        fun of(
            vault: Path,
            data: Path? = DataDir.locate(),
        ) = PushDevices(DataDir.state(vault, data), Passkeys.of(vault, data = data))

        fun id(endpoint: String): String = Tokens.sha256(endpoint).take(12)

        /**
         * The push services of the browsers there are: Chrome and those built on it, Firefox, Safari, Edge.
         * The browser names the address chiro then sends to, so any other is refused: a signed-in browser
         * must not make chiro call hosts of its choice.
         */
        fun isPushService(uri: URI): Boolean {
            val host = uri.host?.lowercase() ?: return false
            return uri.scheme == "https" &&
                uri.port == -1 &&
                uri.userInfo == null &&
                (host == "fcm.googleapis.com" || SERVICES.any { host.endsWith(it) })
        }

        private val SERVICES = listOf(".push.services.mozilla.com", ".push.apple.com", ".notify.windows.com")
    }
}
