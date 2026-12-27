package chiro.server.web

import chiro.core.encryption.Encryption
import chiro.core.mirror.MirrorSelection
import chiro.core.policy.Policies
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import java.util.UUID

internal val OwnerContext.offlinePreview: Boolean get() = environment["CHIRO_OFFLINE_PREVIEW"] == "on"

@Serializable
private data class SaveDevice(
    val change: DeviceChange,
    val confirm: Confirmation,
    val proof: String,
)

@Serializable
private data class DeviceOptions(
    val vault: String,
    val options: CeremonyOptions,
)

@Serializable
private data class RetireDevice(
    val version: Long,
)

@Serializable
private data class Preview(
    val documents: Int,
    val originals: Int,
    val originalBytes: Long,
    val unavailable: Int,
    /** Of [documents], the encrypted ones: opening one asks for the passkey again. */
    val encrypted: Int,
)

@Serializable
private data class TestPasskey(
    val credential: String,
    val name: String,
    /** It opens encrypted documents too. */
    val unlocks: Boolean,
)

@Serializable
private data class TestPasskeys(
    val rpId: String,
    val credential: String,
    val passkeys: List<TestPasskey>,
    val tiers: List<TierChoice>,
    val areas: List<AreaChoice>,
)

internal fun Route.deviceMirrorRoutes(context: OwnerContext) {
    // Default to the sign-in passkey, but allow another enrolled passkey from this instance.
    get("/device-mirrors/test-passkey") {
        val rp = context.relyingParty(call) as? RelyingParty.Ready
        val current = context.passkeys.sessions().firstOrNull { it.id == call.owner.device }
        if (rp == null || current == null) {
            throw ApiException(HttpStatusCode.Conflict, "Sign in with a passkey at chiro’s HTTPS address.")
        }
        val snapshot = context.snapshot()
        val wraps =
            Encryption
                .of(snapshot)
                ?.passkeys
                .orEmpty()
                .filter { it.rp == rp.id }
                .map { it.credential }
        val choices = context.passkeys.all().map { TestPasskey(it.id, it.name, it.id in wraps) }
        call.respond(
            TestPasskeys(rp.id, current.passkey, choices, offlineTiers(context, snapshot), areaChoices(snapshot)),
        )
    }
    val registry = DeviceRegistry(context.data, context.vault.vault)
    get("/device-mirrors") { call.respond(registry.list()) }
    post("/device-mirrors/preview") {
        call.respond(preview(context, call.receive<DeviceScope>()))
    }
    post("/device-mirrors/options") {
        val change = call.receive<DeviceChange>()
        validate(change)
        val vault = if (change.version == 0L) registry.enrollmentVault() else checkNotNull(change.vault)
        val (id, options) =
            context.webAuthn.requestOptions(
                party(context, call),
                WebAuthn.Kind.DEVICE,
                change.copy(vault = vault).binding(call.owner.device),
            )
        call.respond(DeviceOptions(vault, CeremonyOptions(id, options)))
    }

    suspend fun save(
        call: ApplicationCall,
        id: String?,
    ) {
        val (change, confirm, proof) = call.receive<SaveDevice>()
        validate(change)
        if (if (id == null) change.version != 0L else change.version == 0L || change.id != id) {
            throw ApiException(HttpStatusCode.BadRequest, "Choose the current device.")
        }
        change.verify(confirm.ceremony, proof)
        context.webAuthn.authenticate(
            party(context, call),
            confirm.ceremony,
            confirm.credential,
            WebAuthn.Kind.DEVICE,
            change.binding(call.owner.device),
        )
        preview(context, change.scope)
        call.respond(registry.change(change))
    }
    post("/device-mirrors") { save(call, null) }
    put("/device-mirrors/{id}") { save(call, checkNotNull(call.parameters["id"])) }
    deviceSyncRoutes(context, registry)
    // The device's own key is gone with its documents: the owner's session is all it has to say so.
    post("/device-mirrors/{id}/lost") { call.respond(registry.lost(checkNotNull(call.parameters["id"]))) }
    post("/device-mirrors/{id}/retire") {
        call.respond(registry.retire(checkNotNull(call.parameters["id"]), call.receive<RetireDevice>().version))
    }
}

private fun party(
    context: OwnerContext,
    call: ApplicationCall,
): RelyingParty.Ready =
    context.relyingParty(call) as? RelyingParty.Ready
        ?: throw ApiException(HttpStatusCode.Conflict, "Open chiro at its HTTPS address.")

private fun validate(change: DeviceChange) {
    if (change.name.isBlank() ||
        change.name.length > 60 ||
        change.name.any { it.isISOControl() } ||
        change.name != change.name.trim() ||
        change.version < 0 ||
        (change.version > 0 && change.vault == null) ||
        change.publicKey.length !in 1..256 ||
        runCatching { UUID.fromString(change.id).toString() }.getOrNull() != change.id ||
        change.scope.areas.size !in 1..9 ||
        change.scope.areas.any { it.length != 5 } ||
        change.scope.tierLimit.length > 128 ||
        (change.vault?.length ?: 0) > 36
    ) {
        throw ApiException(HttpStatusCode.BadRequest, "Check the device name and selection.")
    }
}

private fun preview(
    context: OwnerContext,
    selection: DeviceScope,
): Preview =
    selected(context) { snapshot, policies ->
        val areas = areaChoices(snapshot).map { it.number }
        val limit = selection.tierLimit
        if (selection.areas.isEmpty() ||
            selection.areas.distinct().size != selection.areas.size ||
            selection.areas.any { it !in areas } ||
            !policies.isKnown(limit)
        ) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "Choose an available tier and at least one vault area.",
            )
        }
        // The owner confirms what they saw: the tiers as they are now, none left out in silence.
        val offline =
            policies.tiers.map { it.id }.filter {
                policies.offline(it) &&
                    policies.rank(it) <= policies.rank(limit)
            }
        if (limit !in offline || selection.tiers != offline) {
            throw ApiException(HttpStatusCode.Conflict, "The tiers allowed offline changed. Reload and choose again.")
        }
        val selected = MirrorSelection(limit, selection.areas).device(snapshot, policies, selection.tiers)
        Preview(
            selected.documents.size,
            if (selection.originals) selected.documents.size else 0,
            if (selection.originals) selected.originalBytes else 0L,
            selected.unavailable,
            selected.documents.count { it.encrypted },
        )
    }

/**
 * [read] on a complete scan with the policies it holds. Whatever keeps the selection from being
 * certain is a refusal, never a smaller selection.
 */
internal fun <T> selected(
    context: OwnerContext,
    asScanned: ((VaultSnapshot) -> Boolean)? = null,
    read: (VaultSnapshot, Policies) -> T,
): T =
    try {
        context.vault.readComplete(asScanned) { snapshot -> read(snapshot, checkNotNull(Policies.of(snapshot))) }
    } catch (e: ApiException) {
        throw e
    } catch (_: Exception) {
        throw ApiException(
            HttpStatusCode.Conflict,
            "Cannot verify the selection. Check the vault and its policies.",
        )
    }
