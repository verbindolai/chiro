package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.encryption.Encryption
import chiro.core.mirror.MirrorSelection
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Frontmatter
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalPathContent
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.readText

/** The header that carries what a device got for its signature. */
internal const val DEVICE_PROOF = "X-Chiro-Device-Proof"

@Serializable
private data class SyncChallenge(
    val challenge: String,
)

@Serializable
private data class SyncAnswer(
    val challenge: String,
    val signature: String,
)

@Serializable
private data class SyncProof(
    val proof: String,
)

@Serializable
private data class SyncAck(
    val generation: String,
    /** Whether the browser promised to keep the documents. */
    val kept: Boolean? = null,
)

/**
 * Everything a device may hold now. A document names its folder and file as the vault does; what the
 * selection leaves out (its flags, its hold, a catalog's notes) is not sent.
 */
@Serializable
internal data class DeviceManifest(
    val generation: String,
    val vault: String,
    val version: Long,
    val scope: DeviceScope,
    /** The tiers the device may hold now, in order. */
    val tiers: List<TierChoice>,
    /** Documents of the selection that stay on the server: flagged, damaged or without an id. */
    val unavailable: Int,
    val documents: List<DeviceDocument>,
    /** With encrypted files only: the vault's key as `encryption.yaml` holds it, wrapped for passkeys. */
    val key: DeviceKey? = null,
)

/** What a passkey's secret opens the vault's key from. Nothing here is a secret. */
@Serializable
internal data class DeviceKey(
    val recipient: String,
    val prfSalt: String,
    val wraps: List<DeviceWrap>,
)

@Serializable
internal data class DeviceWrap(
    val credential: String,
    val rp: String,
    val nonce: String,
    val wrapped: String,
)

/** The device has [generation] already. */
@Serializable
private data class Unchanged(
    val generation: String,
    val unchanged: Boolean,
)

@Serializable
internal data class DeviceDocument(
    val id: String,
    val title: String,
    val folder: String,
    val fileName: String,
    val date: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val tier: String,
    /** As in [DocDetail]: `pdf`, `image`, `markdown`, `text` or `other`. */
    val media: String,
    val size: Long,
    /** The file's version, with the originals only. */
    val sha256: String? = null,
    /** Your notes, with the originals only. */
    val notes: String? = null,
    /** The file is encrypted for the vault's key; [fileName] and [media] are the plain file's. */
    val encrypted: Boolean = false,
)

/**
 * Proofs that a request comes from the installation itself: it signs a challenge once and sends what
 * it got for that with each request of a sync. In memory, for one owner session, one registration at
 * one version and a short while; a restart only asks for another signature.
 */
internal class DeviceProofs(
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Challenge(
        val session: String,
        val device: String,
        val expires: Instant,
    )

    internal class Proof(
        val session: String,
        val device: String,
        val version: Long,
        val expires: Instant,
        /** The manifest the device got last: the only one it can report as complete. */
        @Volatile var issued: DeviceSynced? = null,
    )

    private val challenges = LinkedHashMap<String, Challenge>()
    private val proofs = LinkedHashMap<String, Proof>()

    @Synchronized
    fun challenge(
        session: String,
        device: String,
    ): String {
        val now = clock.instant()
        challenges.values.removeIf { it.expires <= now }
        trim(challenges)
        return secret().also { challenges[it] = Challenge(session, device, now + CHALLENGE) }
    }

    @Synchronized
    fun prove(
        session: String,
        active: ActiveDevice,
        answer: String,
        signature: String,
    ): String {
        val now = clock.instant()
        // Used up by the first answer, right or wrong.
        val asked = challenges.remove(answer)
        if (asked == null || asked.expires <= now || asked.session != session || asked.device != active.device.id) {
            throw missing()
        }
        verifyInstallation(active.publicKey, message(active, answer), signature)
        proofs.values.removeIf { it.expires <= now }
        trim(proofs)
        return secret().also { proofs[it] = Proof(session, active.device.id, active.device.version, now + PROOF) }
    }

    @Synchronized
    fun require(
        call: ApplicationCall,
        active: ActiveDevice,
    ): Proof =
        call.request
            .header(DEVICE_PROOF)
            ?.let { proofs[it] }
            ?.takeIf {
                it.expires > clock.instant() &&
                    it.session == call.owner.device &&
                    it.device == active.device.id &&
                    it.version == active.device.version
            }
            ?: throw missing()

    /** 412: the browser signs once more and goes on. */
    private fun missing() =
        ApiException(HttpStatusCode.PreconditionFailed, "This installation has to identify itself again.")

    private fun trim(map: LinkedHashMap<String, *>) {
        while (map.size >= MOST) map.remove(map.keys.first())
    }

    companion object {
        private const val MOST = 64
        private val CHALLENGE: Duration = Duration.ofMinutes(2)
        private val PROOF: Duration = Duration.ofMinutes(15)
        private val random = SecureRandom()

        private fun secret(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

        /** What the installation signs: never the same words as for a change of its registration. */
        private fun message(
            active: ActiveDevice,
            challenge: String,
        ) = "chiro device sync v1 ${active.vault} ${active.device.id} $challenge"
    }
}

/** What an installation fetches for itself. No answer takes a path, and none is kept by the browser's cache. */
internal fun Route.deviceSyncRoutes(
    context: OwnerContext,
    registry: DeviceRegistry,
) {
    val proofs = DeviceProofs()

    fun active(call: ApplicationCall): ActiveDevice = registry.active(checkNotNull(call.parameters["id"]))

    post("/device-mirrors/{id}/challenge") {
        call.respond(SyncChallenge(proofs.challenge(call.owner.device, active(call).device.id)))
    }
    post("/device-mirrors/{id}/proof") {
        val (challenge, signature) = call.receive<SyncAnswer>()
        call.respond(SyncProof(proofs.prove(call.owner.device, active(call), challenge, signature)))
    }
    get("/device-mirrors/{id}/manifest") {
        val active = active(call)
        val proof = proofs.require(call, active)
        val manifest = withContext(Dispatchers.IO) { manifest(context, registry, active) }
        // A retirement or another selection while the vault was read ends this answer.
        proofs.require(call, active(call))
        proof.issued =
            DeviceSynced(
                manifest.generation,
                Instant.now().toString(),
                manifest.documents.size,
                manifest.documents.count { it.sha256 != null },
                manifest.documents.filter { it.sha256 != null }.sumOf { it.size },
            )
        if (call.request.queryParameters["generation"] == manifest.generation) {
            call.respond(Unchanged(manifest.generation, true))
        } else {
            call.respond(manifest)
        }
    }
    get("/device-mirrors/{id}/files/{doc}") {
        val active = active(call)
        proofs.require(call, active)
        val id = call.parameters["doc"].orEmpty()
        val version = call.request.queryParameters["sha256"]
        val file = withContext(Dispatchers.IO) { original(context, active.device.scope, id, version) }
        proofs.require(call, active(call))
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.toString(),
        )
        call.respond(LocalPathContent(file, ContentType.Application.OctetStream))
    }
    post("/device-mirrors/{id}/ack") {
        val active = active(call)
        val proof = proofs.require(call, active)
        val (generation, kept) = call.receive<SyncAck>()
        val issued =
            proof.issued?.takeIf { it.generation == generation }
                ?: throw ApiException(HttpStatusCode.Conflict, "The selection changed. Sync again.")
        call.respond(registry.synced(active.device.id, proof.version, issued.copy(at = Instant.now().toString()), kept))
    }
}

private fun manifest(
    context: OwnerContext,
    registry: DeviceRegistry,
    active: ActiveDevice,
): DeviceManifest =
    selected(context) { snapshot, policies ->
        val asked = active.device.scope
        val most = policies.rank(asked.tierLimit)
        val tiers =
            policies.tiers.filter {
                policies.rank(it.id) in 0..most && policies.offline(it.id) && asked.tiers?.contains(it.id) != false
            }
        val held = tiers.map { it.id }
        val scope =
            if (asked.tiers == held) asked else registry.holds(active.device.id, active.device.version, held).scope
        val selection = MirrorSelection(scope.tierLimit, scope.areas).device(snapshot, policies, scope.tiers)
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val manifest =
            DeviceManifest(
                generation = "",
                vault = active.vault,
                version = active.device.version,
                scope = scope,
                tiers = tiers.map { TierChoice(it.id, it.name) },
                unavailable = selection.unavailable,
                documents =
                    selection.documents
                        .map { entry(snapshot, resolver, it, scope.originals) }
                        .sortedBy { it.id },
                key =
                    Encryption
                        .of(snapshot)
                        ?.takeIf { scope.originals && selection.documents.any { d -> d.encrypted } }
                        ?.let { e ->
                            val wraps = e.passkeys.map { DeviceWrap(it.credential, it.rp, it.nonce, it.wrapped) }
                            DeviceKey(e.recipient, e.prfSalt, wraps)
                        },
            )
        manifest.copy(generation = Tokens.sha256(Json.encodeToString(manifest)))
    }

private fun entry(
    snapshot: VaultSnapshot,
    resolver: TierResolver,
    document: Document,
    originals: Boolean,
): DeviceDocument {
    val meta = document.meta
    return DeviceDocument(
        id = checkNotNull(meta.id),
        title = meta.title ?: document.plainName.substringBeforeLast('.'),
        folder = document.location.folder,
        fileName = document.plainName,
        date = meta.date?.toString(),
        correspondent = meta.correspondent,
        type = meta.type,
        tags = meta.tags,
        tier = resolver.resolve(document).wanted,
        media = media(document),
        size = checkNotNull(snapshot.sizes[document.path]),
        sha256 = if (originals) hash(snapshot, document) else null,
        // A Markdown document carries its text itself.
        notes = if (originals && document.kind == Document.Kind.FILE) notes(snapshot, document) else null,
        encrypted = document.encrypted,
    )
}

/** What you wrote under `## Notes`; the text chiro read from the file stays in the vault. */
private fun notes(
    snapshot: VaultSnapshot,
    document: Document,
): String? =
    document.notesPath
        ?.let { Frontmatter.parse(snapshot.root.resolve(it).readText())?.body }
        ?.lineSequence()
        ?.dropWhile { it.trim() != "## Notes" }
        ?.drop(1)
        ?.takeWhile { !it.startsWith("## ") }
        ?.joinToString("\n")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/** The scan hashes every file but Markdown. */
private fun hash(
    snapshot: VaultSnapshot,
    document: Document,
): String = snapshot.hashes[document.path] ?: VaultScanner.sha256(snapshot.root.resolve(document.path))

/** The file of [id], if the selection holds it now at [version]. The device then reads the manifest again. */
private fun original(
    context: OwnerContext,
    scope: DeviceScope,
    id: String,
    version: String?,
): Path =
    selected(context, { asScanned(it, id) }) { snapshot, policies: Policies ->
        val document =
            MirrorSelection(scope.tierLimit, scope.areas)
                .device(snapshot, policies, scope.tiers)
                .documents
                .takeIf { scope.originals }
                ?.singleOrNull { it.meta.id == id }
        if (document == null || version == null || hash(snapshot, document) != version) {
            throw ApiException(HttpStatusCode.Conflict, "This document changed or left the selection. Sync again.")
        }
        snapshot.root.resolve(document.path)
    }

/**
 * Whether what decides about the document [id] is on disk as [snapshot] has it: the notes of its
 * folders, its own notes and its file. The policies are read anew each time.
 */
private fun asScanned(
    snapshot: VaultSnapshot,
    id: String,
): Boolean =
    runCatching {
        val document = snapshot.documents.single { it.meta.id == id }

        fun data(path: String) =
            snapshot.root
                .resolve(path)
                .takeIf { it.exists() }
                ?.let { Frontmatter.parse(it.readText())?.data }
        document.location.chain.all { folder ->
            val note = snapshot.folderNotes[folder]
            val own = "$folder/${FolderNote.fileName(folder)}"
            data(note?.path ?: own) == note?.raw && (note?.lost != true || !snapshot.root.resolve(own).exists())
        } &&
            document.notesPath?.let { data(it) } == document.meta.raw &&
            snapshot.root.resolve(document.path).fileSize() == snapshot.sizes[document.path]
    }.getOrDefault(false)
