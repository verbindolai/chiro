package chiro.server.web

import chiro.core.encryption.AgeFile
import chiro.core.encryption.Encryption
import chiro.core.encryption.KeyPin
import chiro.core.encryption.PasskeyWrap
import chiro.core.encryption.Sealed
import chiro.core.journal.AuditRecord
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.owner.Passkey
import chiro.core.plan.Decrypt
import chiro.core.plan.Encrypt
import chiro.core.plan.Op
import chiro.core.policy.TierResolver
import chiro.core.util.Ulid
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

private val log = LoggerFactory.getLogger("chiro.encryption")

@Serializable
data class TierName(
    val id: String,
    val name: String,
)

/** One of this server's passkeys, for the Encryption page: whether it can unlock the vault's key. */
@Serializable
data class UnlockPasskey(
    /** The credential id, base64url: what the browser asks the passkey by. */
    val credential: String,
    val name: String,
    /** Whether `encryption.yaml` holds the key wrapped for it, for this host. */
    val unlocks: Boolean,
    /** The passkey this browser signed in with. */
    val current: Boolean,
)

/** A wrapped key as `encryption.yaml` has it. Nothing in it is secret: only its passkey opens it. */
@Serializable
data class WrapView(
    val credential: String,
    val name: String,
    val rp: String,
    val added: String,
    val nonce: String,
    val wrapped: String,
    /** Whether it belongs to a passkey of this server at this address, so it can unlock here. */
    val here: Boolean,
)

@Serializable
data class EncryptionView(
    val enabled: Boolean,
    /**
     * Why chiro encrypts nothing though encryption is on: `encryption.yaml` is gone, cannot be
     * read, or names another key than the one chiro noted when it was turned on.
     */
    val problem: String? = null,
    val recipient: String? = null,
    val created: String? = null,
    val prfSalt: String? = null,
    /** The host passkeys belong to here; null where passkeys do not work (no https address). */
    val rpId: String? = null,
    val wraps: List<WrapView> = emptyList(),
    val passkeys: List<UnlockPasskey> = emptyList(),
    /** The tiers that allow encryption (`policies.yaml`): their documents are encrypted while it is on. */
    val tiers: List<TierName>,
    /** Filed documents in those tiers. */
    val inTiers: Int,
    /** What belongs encrypted and is not: those of them, and [plainInTrash]. */
    val plain: Int,
    /** In the trash and not encrypted: trashed from such a tier, or an earlier file of a document there. */
    val plainInTrash: Int = 0,
    /** Encrypted documents whose tier does not allow encryption. */
    val outside: Int,
    /** Every encrypted document, the inbox and the trash included. */
    val encrypted: Int,
)

@Serializable
data class SetupStart(
    /** The public key (`age1…`) of the key the browser made. */
    val recipient: String,
)

@Serializable
data class SetupOptions(
    val setup: String,
    /** Options for `navigator.credentials.get()`: the touch that turns encryption on. */
    val publicKey: JsonObject,
    /** A random value encrypted to the public key, base64url: the browser proves its key opens it. */
    val probe: String,
)

/** The private key as the browser wrapped it for the passkey that was just touched. */
@Serializable
data class WrapRequest(
    val nonce: String,
    val wrapped: String,
)

@Serializable
data class WrapOptions(
    val ceremony: String,
    /** Options for `navigator.credentials.get()`: the touch of the passkey that is let in. */
    val publicKey: JsonObject,
)

@Serializable
data class WrapFinish(
    val ceremony: String,
    /** The passkey's answer to [WrapOptions.publicKey]; the wrap is recorded for the passkey that gave it. */
    val credential: JsonObject,
    val nonce: String,
    val wrapped: String,
)

@Serializable
data class SetupFinish(
    val credential: JsonObject,
    /** The decrypted probe, base64url. */
    val probe: String,
    val prfSalt: String,
    val wrap: WrapRequest? = null,
)

@Serializable
data class SealPlanRequest(
    /**
     * `settle`: encrypt what the tiers that allow it hold plain, decrypt what left them. `decrypt`:
     * every encrypted document.
     */
    val kind: String,
)

/**
 * The turn-ons that wait for their passkey: the public key the browser sent, the value chiro
 * encrypted to it, and the WebAuthn ceremony, for ten minutes and for the session that asked.
 */
class EncryptionSetups(
    private val clock: Clock = Clock.systemUTC(),
) {
    class Pending(
        val recipient: String,
        val probe: ByteArray,
        val ceremony: String,
        val session: String,
        val expires: Instant,
    )

    private val pending = LinkedHashMap<String, Pending>()

    @Synchronized
    fun start(
        recipient: String,
        probe: ByteArray,
        ceremony: String,
        session: String,
    ): String {
        val now = clock.instant()
        pending.values.removeIf { !it.expires.isAfter(now) }
        while (pending.size >= MAX) pending.remove(pending.keys.first())
        val id = Ulid.next(now)
        pending[id] = Pending(recipient, probe, ceremony, session, now.plus(TTL))
        return id
    }

    /** The setup [id] of [session], once. */
    @Synchronized
    fun take(
        id: String,
        session: String,
    ): Pending? = pending.remove(id)?.takeIf { it.session == session && it.expires.isAfter(clock.instant()) }

    companion object {
        private val TTL: Duration = Duration.ofMinutes(10)
        private const val MAX = 20
    }
}

/**
 * Encryption of the tiers that allow it. The server only ever holds the public key: it
 * encrypts, lists and counts, and takes the wraps and the decrypted files the owner's browser
 * makes. The private key, the recovery key and what a passkey gives never come here.
 */
internal fun Route.encryptionRoutes(context: OwnerContext) {
    get("/encryption") {
        call.respond(view(context, call))
    }
    // Step one of turning it on: the browser made a key and shows its recovery key; chiro
    // answers with the passkey touch it wants and a value only that key can open.
    post("/encryption/setup") {
        val rp = readyParty(context, call)
        val recipient = call.receive<SetupStart>().recipient.trim()
        if (!AgeFile.isRecipient(recipient)) {
            throw ApiException(HttpStatusCode.BadRequest, "That is not an age public key (age1…).")
        }
        val snapshot = context.snapshot()
        if (Encryption.path(snapshot) != null) throw ApiException(HttpStatusCode.Conflict, ON_ALREADY)
        if (context.policies(snapshot).encrypted.isEmpty()) throw ApiException(HttpStatusCode.Conflict, NO_TIER)
        // A second key beside documents encrypted to a first would leave those to the recovery key alone.
        val left = snapshot.documents.count { it.encrypted }
        if (left > 0) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "$left document(s) are encrypted to an earlier key, and encryption.yaml is gone. Bring the file back " +
                    "from a backup, or decrypt them with the recovery key first.",
            )
        }
        val (ceremony, options) = context.webAuthn.confirmOptions(rp, call.owner.device, WebAuthn.Purpose.ENCRYPTION_ON)
        val probe = ByteArray(32).also { RANDOM.nextBytes(it) }
        val id = context.encryptionSetups.start(recipient, probe, ceremony, call.owner.device)
        call.respond(SetupOptions(id, options, B64E.encodeToString(Age.encrypt(probe, recipient))))
    }
    // Step two: a passkey's touch, checked as a sign-in is, so that a stolen session alone turns
    // nothing on; and the opened probe, so that no document is encrypted to a key that does not
    // open it.
    post("/encryption/setup/{id}") {
        val rp = readyParty(context, call)
        val answer = call.receive<SetupFinish>()
        val pending =
            context.encryptionSetups.take(call.parameters["id"].orEmpty(), call.owner.device)
                ?: throw ApiException(HttpStatusCode.Conflict, "This step is old or was used. Start again.")
        val passkey =
            context.webAuthn.confirm(
                rp,
                pending.ceremony,
                answer.credential,
                call.owner.device,
                WebAuthn.Purpose.ENCRYPTION_ON,
            )
        val opened = runCatching { B64.decode(answer.probe) }.getOrNull()
        if (opened == null || !MessageDigest.isEqual(opened, pending.probe)) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "The key in this browser does not open what chiro encrypts to it. Nothing was turned on: start again.",
            )
        }
        if (!SALT.matches(answer.prfSalt)) throw ApiException(HttpStatusCode.BadRequest, "The salt is not 32 bytes.")
        val now = now()
        val wrap = answer.wrap?.let { wrapOf(it, passkey, rp, now) }
        val settings = Encryption(pending.recipient, now, answer.prfSalt, listOfNotNull(wrap))
        change(context, call, "on", urgent = true) { text, _ ->
            if (text != null) throw ApiException(HttpStatusCode.Conflict, ON_ALREADY)
            settings
        }
        call.respond(view(context, call))
    }
    // One more passkey is let in by its own touch, which chiro checks as it checks a sign-in: a
    // session alone adds no one. The same touch gives the browser the secret it wraps the key with.
    post("/encryption/passkeys/options") {
        val rp = readyParty(context, call)
        if (Encryption.path(context.snapshot()) == null) throw ApiException(HttpStatusCode.Conflict, OFF)
        val (ceremony, options) =
            context.webAuthn.confirmOptions(rp, call.owner.device, WebAuthn.Purpose.ENCRYPTION_PASSKEY)
        call.respond(WrapOptions(ceremony, options))
    }
    post("/encryption/passkeys") {
        val rp = readyParty(context, call)
        val request = call.receive<WrapFinish>()
        val passkey =
            context.webAuthn.confirm(
                rp,
                request.ceremony,
                request.credential,
                call.owner.device,
                WebAuthn.Purpose.ENCRYPTION_PASSKEY,
            )
        val wrap = wrapOf(WrapRequest(request.nonce, request.wrapped), passkey, rp, now())
        change(context, call, "passkey added ${passkey.name}", urgent = false) { text, _ ->
            val settings = settings(text)
            // A wrap is never replaced, not even by its own passkey: what unlocks keeps unlocking until it is removed.
            if (settings.passkeys.any { it.credential == wrap.credential && it.rp == wrap.rp }) {
                throw ApiException(HttpStatusCode.Conflict, "“${passkey.name}” can unlock already.")
            }
            settings.copy(passkeys = settings.passkeys + wrap)
        }
        call.respond(view(context, call))
    }
    delete("/encryption/passkeys/{credential}") {
        val credential = call.parameters["credential"].orEmpty()
        var name = ""
        change(context, call, { "passkey removed $name" }, urgent = true) { text, _ ->
            val settings = settings(text)
            val gone = settings.passkeys.filter { it.credential == credential }
            if (gone.isEmpty()) throw ApiException(HttpStatusCode.NotFound, "This passkey cannot unlock already.")
            name = gone.first().name
            settings.copy(passkeys = settings.passkeys - gone.toSet())
        }
        call.respond(view(context, call))
    }
    // Off only once nothing is encrypted: the file holds the wraps, and without them only the
    // recovery key would open what is left.
    post("/encryption/off") {
        change(context, call, "off", urgent = true) { text, snapshot ->
            if (text == null) throw ApiException(HttpStatusCode.Conflict, OFF)
            val left = snapshot.documents.count { it.encrypted }
            if (left > 0) {
                throw ApiException(
                    HttpStatusCode.Conflict,
                    "$left document(s) are still encrypted, the trash included. Decrypt them first: with encryption " +
                        "off no passkey could unlock them.",
                )
            }
            null
        }
        call.respond(view(context, call))
    }
    // One plan that brings encryption and tiers in step, or that decrypts everything.
    post("/encryption/plan") {
        val kind = call.receive<SealPlanRequest>().kind
        val snapshot = context.snapshot()
        val sealed = Sealed.of(snapshot, context.policies(snapshot))
        val state = context.vault.encryptionState(snapshot)
        val ops =
            when (kind) {
                "settle" ->
                    // While chiro refuses to encrypt, the plan is refused with the reason.
                    (if (state.settings != null || state.refused != null) sealed.plain else emptyList())
                        .sortedBy { it.path }
                        .map { Encrypt(it.meta.id!!) } +
                        sealed.outside.sortedBy { it.path }.map { Decrypt(it.meta.id!!) }
                "decrypt" ->
                    sealed.encrypted.filter { it.meta.id != null }.sortedBy { it.path }.map {
                        Decrypt(
                            it.meta.id!!,
                        )
                    }
                else -> throw ApiException(HttpStatusCode.BadRequest, "There is no such plan.")
            }
        if (ops.isEmpty()) {
            throw ApiException(HttpStatusCode.Conflict, "There is nothing to do: every document is as its tier asks.")
        }
        val plan = proposing { context.vault.propose(ops, by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // The file the browser decrypted for a waiting plan's `decrypt`. chiro takes it only when
    // its SHA-256 is the one it kept when it encrypted the document.
    put("/plans/{id}/decrypted/{doc}") {
        val id = call.parameters["id"].orEmpty()
        val doc = call.parameters["doc"].orEmpty()
        if (!OwnerContext.ID.matches(id) || !OwnerContext.ID.matches(doc)) {
            throw ApiException(HttpStatusCode.NotFound, "This plan is gone: it was applied, rejected or it expired.")
        }
        try {
            withContext(Dispatchers.IO) {
                call.receiveChannel().toInputStream().use { context.vault.stageDecrypted(id, doc, it) }
            }
        } catch (e: IllegalArgumentException) {
            throw ApiException(HttpStatusCode.Conflict, sentence(e.message ?: "chiro did not take the file."))
        }
        call.respond(Done())
    }
}

/** Takes the wrap of a passkey that was removed out of `encryption.yaml`: it can no longer unlock. */
internal fun forgetWrap(
    context: OwnerContext,
    call: ApplicationCall,
    passkey: Passkey,
) {
    val snapshot = context.snapshot()
    if (Encryption.of(snapshot)?.passkeys?.none { it.credential == passkey.id } != false) return
    change(context, call, "passkey removed ${passkey.name}", urgent = false) { text, _ ->
        val settings = settings(text)
        settings.copy(passkeys = settings.passkeys.filterNot { it.credential == passkey.id })
    }
}

private fun view(
    context: OwnerContext,
    call: ApplicationCall,
): EncryptionView {
    val snapshot = context.snapshot()
    val policies = context.policies(snapshot)
    val sealed = Sealed.of(snapshot, policies)
    val file = Encryption.path(snapshot)
    val state = context.vault.encryptionState(snapshot)
    val settings = state.settings
    val rp = context.relyingParty(call) as? RelyingParty.Ready
    val mine = context.passkeys.all()
    val current =
        context.passkeys
            .sessions()
            .firstOrNull { it.id == call.owner.device }
            ?.passkey
    return EncryptionView(
        enabled = file != null,
        problem = state.refused?.let(::sentence),
        recipient = settings?.recipient,
        created = settings?.created,
        prfSalt = settings?.prfSalt,
        rpId = rp?.id,
        wraps =
            settings?.passkeys.orEmpty().map { w ->
                WrapView(
                    w.credential,
                    w.name,
                    w.rp,
                    w.added,
                    w.nonce,
                    w.wrapped,
                    here = w.rp == rp?.id && mine.any { it.id == w.credential },
                )
            },
        passkeys =
            mine.map { p ->
                UnlockPasskey(
                    p.id,
                    p.name,
                    unlocks = settings?.passkeys.orEmpty().any { it.credential == p.id && it.rp == rp?.id },
                    current = p.id == current,
                )
            },
        tiers = policies.encrypted.map { TierName(it.id, it.name) },
        inTiers = sealed.asked.size,
        plain = sealed.plain.size,
        plainInTrash = sealed.trashed.size,
        outside = sealed.outside.size,
        encrypted = sealed.encrypted.size,
    )
}

private fun settings(text: String?): Encryption {
    if (text == null) throw ApiException(HttpStatusCode.Conflict, OFF)
    return try {
        Encryption.parse(text)
    } catch (e: IllegalArgumentException) {
        throw ApiException(HttpStatusCode.Conflict, sentence(e.message ?: "encryption.yaml cannot be read."))
    }
}

private fun wrapOf(
    request: WrapRequest,
    passkey: Passkey,
    rp: RelyingParty.Ready,
    now: String,
): PasskeyWrap {
    if (!Encryption.NONCE.matches(request.nonce) ||
        !BYTES.matches(request.wrapped) ||
        request.wrapped.length > MAX_WRAP
    ) {
        throw ApiException(HttpStatusCode.BadRequest, "That is not a wrapped key.")
    }
    return PasskeyWrap(passkey.id, passkey.name, rp.id, now, request.nonce, request.wrapped)
}

private fun change(
    context: OwnerContext,
    call: ApplicationCall,
    what: String,
    urgent: Boolean,
    edit: (text: String?, snapshot: VaultSnapshot) -> Encryption?,
) = change(context, call, { what }, urgent, edit)

/**
 * Writes `encryption.yaml` (or removes it, for null) under the vault lock, journals the change,
 * puts it in the audit log and tells the owner's phone: every change to who can unlock is one the
 * owner should hear of.
 */
private fun change(
    context: OwnerContext,
    call: ApplicationCall,
    what: () -> String,
    urgent: Boolean,
    edit: (text: String?, snapshot: VaultSnapshot) -> Encryption?,
) {
    changing(context) { text, snapshot ->
        val folder =
            snapshot.systemFiles.firstOrNull { it.endsWith("/policies.yaml") }?.substringBeforeLast('/')
                ?: throw ApiException(HttpStatusCode.Conflict, OwnerContext.NO_POLICIES)
        val settings = edit(text, snapshot)
        // A file that is not the one chiro turned on is not written on: who can unlock is decided
        // on the owner's file, and the owner sees first what happened to it.
        val refused = context.vault.encryptionState(snapshot).refused
        if (refused != null && text != null && settings != null) {
            throw ApiException(HttpStatusCode.Conflict, sentence(refused))
        }
        val event =
            JournalEvent(
                type = JournalEvent.ENCRYPTION_CHANGED,
                by = "user",
                path = "$folder/${Encryption.FILE}",
                change = what(),
            )
        settings?.yaml() to listOf(event)
    }
    // The snapshot the app answers from shows the file as it is now.
    context.vault.sync()
    val change = what()
    log.info("Session {} ({}) changed encryption: {}", call.owner.device, call.owner.name, change)
    runCatching {
        context.vault.audit()?.append(
            AuditRecord(
                by = "user",
                request = Ulid.next(),
                tool = "encryption",
                decision = change,
                target = Encryption.FILE,
            ),
        )
    }.onFailure { log.warn("The audit log was not written: {}", it.message) }
    context.notifier?.notice(
        "chiro: encryption $change",
        "Encryption of documents: $change, in the web app. If you did not do this, sign out every browser " +
            "and check the Encryption page.",
        urgent = urgent,
        page = "/encryption",
    )
}

/** [VaultService.changeEncryption], with a key that could not be noted as an answer the page shows. */
private fun changing(
    context: OwnerContext,
    edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String?, List<JournalEvent>>,
) {
    try {
        context.vault.changeEncryption(edit)
    } catch (e: KeyPin.NotNoted) {
        throw ApiException(HttpStatusCode.Conflict, sentence(e.message ?: "chiro cannot note the encryption key."))
    }
}

/** What stood against its tier before a change, by document id: plain where it belongs encrypted, and the reverse. */
internal class Unsettled(
    val plain: Set<String> = emptySet(),
    val outside: Set<String> = emptySet(),
)

/** For [settleAfterTierChange], from before a change. Empty while encryption is off. */
internal fun unsettled(context: OwnerContext): Unsettled =
    runCatching {
        val snapshot = context.snapshot()
        if (context.vault.encryptionState(snapshot).settings == null) return Unsettled()
        val sealed = Sealed.of(snapshot, context.policies(snapshot))
        Unsettled(
            sealed.plain.mapNotNullTo(mutableSetOf()) { it.meta.id },
            sealed.outside.mapNotNullTo(mutableSetOf()) { it.meta.id },
        )
    }.getOrDefault(Unsettled())

/**
 * After the owner changed tiers in the app (a folder's settings, the policies): the plan that
 * encrypts what the change took into a tier that allows encryption, waiting for them like any
 * plan, and a sentence about it for the answer. With [decrypt], for a change that stopped a tier's
 * encryption, also the plan that decrypts what it left encrypted, which needs the owner's key.
 * [before] is [unsettled] from before the change: a document that stood against its tier already
 * is not this change's, and one that a waiting plan settles needs no second plan. So a save that
 * changes nothing here proposes nothing. Null when encryption is off or there is nothing to do.
 * The change itself is saved either way; `chiro doctor` names what is left.
 */
internal fun settleAfterTierChange(
    context: OwnerContext,
    before: Unsettled,
    decrypt: Boolean = false,
): String? {
    val waiting =
        runCatching {
            context.vault.sync()
            val snapshot = context.snapshot()
            if (context.vault.encryptionState(snapshot).settings == null) return null
            val policies = context.policies(snapshot)
            val planned =
                context.vault.pendingPlans().flatMapTo(mutableSetOf()) { plan ->
                    plan.ops.mapNotNull { (it as? Encrypt)?.doc ?: (it as? Decrypt)?.doc }
                }
            val sealed = Sealed.of(snapshot, policies)
            val took =
                sealed.plain
                    .filter {
                        it.meta.id !in before.plain && it.meta.id !in planned
                    }.sortedBy { it.path }
            val left =
                if (decrypt) {
                    sealed.outside
                        .filter {
                            it.meta.id !in before.outside && it.meta.id !in planned
                        }.sortedBy { it.path }
                } else {
                    emptyList()
                }

            fun plan(
                ops: List<Op>,
                state: String,
                waits: String,
            ): String? {
                if (ops.isEmpty()) return null
                val count = if (ops.size == 1) "1 document is" else "${ops.size} documents are"
                return runCatching { context.vault.propose(ops, by = "user") }.fold(
                    { "$count $state: $waits" },
                    { "$count $state, and chiro could not plan it: ${sentence(it.message ?: "see Encryption.")}" },
                )
            }
            // A document in the trash belongs with the tier it came from, which its place no longer says.
            val resolver = TierResolver(policies, snapshot.folderNotes)
            val filed = took.filter { it.location.zone == Location.Zone.VAULT }
            val into = filed.map { resolver.resolve(it).wanted }.toSet()
            val named = policies.encrypted.filter { into.isEmpty() || it.id in into }
            val tiers = named.joinToString(" or ") { it.name }
            listOfNotNull(
                plan(
                    took.map { Encrypt(it.meta.id!!) },
                    "in $tiers now and not encrypted",
                    "a plan that encrypts them waits for you under Plans.",
                ),
                plan(
                    left.map { Decrypt(it.meta.id!!) },
                    "still encrypted, though the tier no longer is",
                    "a plan that decrypts them with your key waits for you under Plans.",
                ),
            ).joinToString(" ").ifEmpty { null }
        }
    return waiting.getOrElse {
        log.warn("After a tier change: could not look for documents to encrypt or decrypt: {}", it.message)
        null
    }
}

/** The relying party, or a 409 that says why passkeys do not work here. */
private fun readyParty(
    context: OwnerContext,
    call: ApplicationCall,
): RelyingParty.Ready =
    when (val rp = context.relyingParty(call)) {
        is RelyingParty.Ready -> rp
        is RelyingParty.Refused -> throw ApiException(HttpStatusCode.Conflict, rp.message)
    }

private fun now(): String = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()

private const val ON_ALREADY = "Encryption is on already."
private const val OFF = "Encryption is off."
private const val NO_TIER = "No tier allows encryption. Allow it for a tier under Policies first."
private const val MAX_WRAP = 512
private val RANDOM = SecureRandom()
private val B64 = Base64.getUrlDecoder()
private val B64E = Base64.getUrlEncoder().withoutPadding()
private val SALT = Regex("[A-Za-z0-9_-]{43}")
private val BYTES = Regex("[A-Za-z0-9_-]{8,}")
