package chiro.server.web

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

@Serializable
internal data class DeviceScope(
    val tierLimit: String,
    val areas: List<String>,
    val originals: Boolean,
    /** The tiers up to the limit that allowed offline copies when the owner confirmed; null from before they could say. */
    val tiers: List<String>? = null,
)

@Serializable
internal data class DeviceChange(
    val id: String,
    val name: String,
    val scope: DeviceScope,
    val publicKey: String,
    val version: Long,
    val vault: String? = null,
) {
    // WebAuthn binds the entire proposed change to the owner's session. The installation
    // signs the same single-use ceremony id with its own non-exportable Web Crypto key.
    fun binding(session: String): String = "$session " + Json.encodeToString(this)

    fun verify(
        ceremony: String,
        proof: String,
    ) {
        verifyInstallation(publicKey, "chiro device v1 $ceremony", proof)
    }
}

/** Whether the installation that holds [publicKey]'s private half signed [message]; refused otherwise. */
internal fun verifyInstallation(
    publicKey: String,
    message: String,
    proof: String,
) {
    val ok =
        runCatching {
            val decode = Base64.getUrlDecoder()
            val encoded = decode.decode(publicKey)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as ECPublicKey
            require(key.params.curve.field.fieldSize == 256 && key.encoded.contentEquals(encoded))
            require(Base64.getUrlEncoder().withoutPadding().encodeToString(encoded) == publicKey)
            val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
            verifier.initVerify(key)
            verifier.update(message.toByteArray())
            verifier.verify(decode.decode(proof))
        }.getOrDefault(false)
    if (!ok) throw ApiException(HttpStatusCode.Forbidden, "Cannot verify this installation.")
}

@Serializable
internal data class DeviceView(
    val id: String,
    val name: String,
    val scope: DeviceScope,
    val version: Long,
    val retired: String? = null,
    /** What the device last verified in its own storage; gone after a change of the selection. */
    val synced: DeviceSynced? = null,
    /** Whether its browser promised to keep the documents, as of the last sync; null from before it said so. */
    val kept: Boolean? = null,
    /** When the device noticed that its browser had deleted them; gone after the next complete sync. */
    val lost: String? = null,
)

/** A complete copy as the device reported it: it says nothing about what the device holds since. */
@Serializable
internal data class DeviceSynced(
    val generation: String,
    val at: String,
    val documents: Int,
    val files: Int,
    val bytes: Long,
)

/** A registration that may sync now. */
internal class ActiveDevice(
    val vault: String,
    val publicKey: String,
    val device: DeviceView,
)

@Serializable
internal data class DeviceList(
    val vault: String?,
    val devices: List<DeviceView>,
)

@Serializable
private data class Entry(
    val device: DeviceView,
    val publicKey: String,
)

@Serializable
private data class Registry(
    val root: String,
    val vault: String,
    val entries: List<Entry>,
)

/** Single writer in CHIRO_DATA. Never recreate a registration from a browser id alone. */
internal class DeviceRegistry(
    private val data: Path?,
    private val vault: Path,
) {
    private fun <T> locked(action: (Path, String, Registry?) -> T): T =
        synchronized(lock) {
            try {
                val dir = checkNotNull(data).toRealPath()
                val root = vault.toRealPath()
                check(!dir.startsWith(root))
                val identity =
                    checkNotNull(
                        Files.readAttributes(root, BasicFileAttributes::class.java).fileKey(),
                    ).toString()
                val file = dir.resolve("device-mirrors.json")
                val lockFile = dir.resolve("device-mirrors.lock")
                FileChannel
                    .open(
                        lockFile,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS,
                    ).use { channel ->
                        channel.lock().use {
                            val registry =
                                if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                                    null
                                } else {
                                    check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                                    Json.decodeFromString<Registry>(file.readText()).also { check(it.root == identity) }
                                }
                            action(file, identity, registry)
                        }
                    }
            } catch (e: ApiException) {
                throw e
            } catch (_: Exception) {
                throw ApiException(
                    HttpStatusCode.Conflict,
                    "Cannot verify the device list. Check the vault and CHIRO_DATA outside it.",
                )
            }
        }

    private fun save(
        file: Path,
        next: Registry,
    ) {
        val temp = Files.createTempFile(file.parent, ".devices-", ".tmp")
        try {
            temp.writeText(Json.encodeToString(next))
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.deleteIfExists()
        }
    }

    fun list(): DeviceList =
        locked { _, _, state ->
            DeviceList(state?.vault, state?.entries.orEmpty().map { it.device })
        }

    fun enrollmentVault(): String =
        locked { file, identity, state ->
            state?.vault ?: Registry(identity, UUID.randomUUID().toString(), emptyList()).also { save(file, it) }.vault
        }

    fun change(request: DeviceChange): DeviceView =
        locked { file, _, state ->
            val current = state ?: conflict()
            if (request.vault != current.vault) conflict()
            val old = current.entries.singleOrNull { it.device.id == request.id }
            if (request.version == 0L) {
                if (old != null ||
                    current.entries.any { it.publicKey == request.publicKey }
                ) {
                    conflict()
                }
            } else if (old == null ||
                request.version != old.device.version ||
                old.device.retired != null ||
                old.publicKey != request.publicKey
            ) {
                conflict()
            }
            val device = DeviceView(request.id, request.name, request.scope, request.version + 1)
            val next = current.entries.filterNot { it.device.id == request.id } + Entry(device, request.publicKey)
            save(file, current.copy(entries = next))
            device
        }

    /** The registration [id], which must still be active: retirement is an answer of its own. */
    fun active(id: String): ActiveDevice = locked { _, _, state -> active(state, id) }

    private fun active(
        state: Registry?,
        id: String,
    ): ActiveDevice {
        val entry =
            state?.entries?.singleOrNull { it.device.id == id }
                ?: throw ApiException(HttpStatusCode.NotFound, "chiro does not know this device. Set it up again.")
        if (entry.device.retired != null) throw ApiException(HttpStatusCode.Gone, "This device was retired.")
        return ActiveDevice(state.vault, entry.publicKey, entry.device)
    }

    /** Notes the copy a device verified, if its registration is still at [version]. Safe to repeat. */
    fun synced(
        id: String,
        version: Long,
        copy: DeviceSynced,
        kept: Boolean?,
    ): DeviceView =
        locked { file, _, state ->
            val device = active(state, id).device
            if (device.version != version) conflict()
            val next = device.copy(synced = copy, kept = kept, lost = null)
            val entries = state!!.entries.map { if (it.device.id == id) it.copy(device = next) else it }
            save(file, state.copy(entries = entries))
            next
        }

    /** Notes that the browser of [id] deleted its documents, the first time it says so. */
    fun lost(id: String): DeviceView =
        locked { file, _, state ->
            val device = active(state, id).device
            if (device.lost != null) return@locked device
            val next = device.copy(lost = Instant.now().toString())
            val entries = state!!.entries.map { if (it.device.id == id) it.copy(device = next) else it }
            save(file, state.copy(entries = entries))
            log.warn(
                "The browser of device \"{}\" deleted its offline documents (last complete sync {}, protected: {})",
                device.name,
                device.synced?.at ?: "never",
                device.kept ?: "unknown",
            )
            next
        }

    /**
     * Notes the [tiers] a device holds from now on, never more than its owner confirmed: one that
     * stopped being allowed offline comes back only with a new confirmation.
     */
    fun holds(
        id: String,
        version: Long,
        tiers: List<String>,
    ): DeviceView =
        locked { file, _, state ->
            val device = active(state, id).device
            if (device.version != version || device.scope.tiers?.containsAll(tiers) == false) conflict()
            val next = device.copy(scope = device.scope.copy(tiers = tiers))
            val entries = state!!.entries.map { if (it.device.id == id) it.copy(device = next) else it }
            save(file, state.copy(entries = entries))
            next
        }

    fun retire(
        id: String,
        version: Long,
    ): DeviceView =
        locked { file, _, state ->
            val current = state ?: conflict()
            val old = current.entries.singleOrNull { it.device.id == id } ?: conflict()
            if (old.device.version != version || old.device.retired != null) conflict()
            val device = old.device.copy(retired = Instant.now().toString(), version = version + 1)
            save(file, current.copy(entries = current.entries.map { if (it == old) it.copy(device = device) else it }))
            device
        }

    private fun conflict(): Nothing =
        throw ApiException(
            HttpStatusCode.Conflict,
            "This device changed or is no longer registered. Reload and check it.",
        )

    private companion object {
        val lock = Any()
        val log: Logger = LoggerFactory.getLogger("chiro.offline")
    }
}
