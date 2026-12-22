package chiro.server

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.encryption.Encryption
import chiro.core.encryption.KeyPin
import chiro.core.encryption.Sealed
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkeys
import chiro.core.plan.Decrypt
import chiro.core.plan.Encrypt
import chiro.core.policy.Policies
import chiro.core.service.VaultService
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the owner hears of, and what the server refuses, when someone other than the owner
 * reaches for the encryption: a new passkey, a tier that changes under documents, an
 * `encryption.yaml` that is not the one that was turned on.
 */
class EncryptionGuardsApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-encryption-guards-api")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }

    /** Outside the vault, as the data folder is. */
    private val pin = KeyPin(root.resolve("data/encryption-key"))
    private val service = VaultService(vault, keyPin = pin).also { it.sync() }
    private val store = Passkeys.of(vault)
    private val origin = "http://localhost"
    private val settings = vault.resolve("00-09 System/01 Chiro/${Encryption.FILE}")
    private val identity = Age.generateIdentity()
    private val recipient = Age.recipientOf(identity)
    private val power = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"

    /** Every push, as title, text and whether it was urgent. */
    private val pushes = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
    private val notifier =
        object : Notifier {
            override fun approvalWaiting(
                request: ApprovalRequest,
                link: String,
            ) = Unit

            override fun notice(
                title: String,
                message: String,
                urgent: Boolean,
            ) {
                pushes += Triple(title, message, urgent)
            }
        }

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application {
            chiroModule(
                service,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                pushes = notifier,
            )
        }
    }

    private suspend fun OwnerBrowser.turnOn(authenticator: SoftAuthenticator) {
        val start = postJson("/api/encryption/setup", """{"recipient":"$recipient"}""").jsonObject
        val probe = Age.decrypt(Base64.getUrlDecoder().decode(start["probe"]!!.jsonPrimitive.content), identity)
        val finish =
            buildJsonObject {
                put("credential", authenticator.get(start["publicKey"]!!.jsonObject))
                put("probe", Base64.getUrlEncoder().withoutPadding().encodeToString(probe))
                put("prfSalt", "S".repeat(43))
                putJsonObject("wrap") {
                    put("nonce", "bm9uY2Vub25jZW5v")
                    put("wrapped", "d3JhcHBlZC1rZXktYnl0ZXM")
                }
            }
        postJson("/api/encryption/setup/${start["setup"]!!.jsonPrimitive.content}", finish.toString())
    }

    private fun titles() = pushes.map { it.first }

    @Test
    fun `every new passkey is told to the owner's phone, however it was made`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = signedInWith(laptop, vault)
            // The one from the shell's link.
            assertEquals(1, titles().count { it.contains("new passkey") }, titles().toString())
            assertTrue(pushes.single { it.first.contains("new passkey") }.third, "it is urgent")

            // One more in the signed-in browser, after the touch of the first.
            val phone = SoftAuthenticator(origin)
            val touch = browser.touch(laptop, "add")
            val options = browser.postJson("/api/passkeys/register/options", """{"confirm":$touch}""").jsonObject
            val created =
                buildJsonObject {
                    put("ceremony", options["ceremony"]!!)
                    put("name", "Phone")
                    put("credential", phone.create(options["publicKey"]!!.jsonObject))
                }
            browser.postJson("/api/passkeys/register", created.toString())
            assertEquals(2, titles().count { it.contains("new passkey") }, titles().toString())
            assertContains(pushes.last().second, "Phone")
            assertContains(pushes.last().second, "remove it on the Passkeys page")
            assertEquals(2, store.all().size)
        }

    @Test
    fun `a tier set on a folder makes the plan that encrypts what it took into the last tier`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = signedInWith(laptop, vault)
            browser.turnOn(laptop)
            assertEquals(recipient, pin.read(), "the key is noted when encryption is turned on")
            val inFolder =
                service.snapshot!!
                    .documents
                    .filter { it.location.folder == power }
                    .mapNotNull { it.meta.id }
            assertTrue(inFolder.isNotEmpty())
            assertTrue(service.pendingPlans().none { plan -> plan.ops.any { it is Encrypt } })
            val plainBefore =
                service.snapshot!!
                    .let { Sealed.of(it, Policies.of(it)!!) }
                    .plain
                    .mapNotNull { it.meta.id }
                    .toSet()

            val body =
                buildJsonObject {
                    put("folder", power)
                    put("tier", "sealed")
                }
            val saved = browser.put("/api/folders/settings", body.toString())
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            assertContains(saved.bodyAsText(), "in Sealed now and not encrypted: a plan that encrypts them waits")

            fun encrypting() = service.pendingPlans().filter { plan -> plan.ops.any { it is Encrypt } }
            val plan = encrypting().single()
            assertEquals("user", plan.by)
            // What the change took into the last tier (the folder's documents, and one trashed from
            // it), not what was plain there before it.
            val planned = plan.ops.map { (it as Encrypt).doc }.toSet()
            assertTrue(planned.containsAll(inFolder), "the folder's documents are not in the plan")
            assertTrue(
                plainBefore.isNotEmpty() && planned.none { it in plainBefore },
                "it encrypts what was there before",
            )

            // A save that changes no tier proposes no second plan.
            val other =
                buildJsonObject {
                    put("folder", power)
                    put("tier", "sealed")
                    put("ocrOff", true)
                }
            val again = browser.put("/api/folders/settings", other.toString())
            assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
            assertTrue(!again.bodyAsText().contains("not encrypted"), again.bodyAsText())
            assertEquals(listOf(plan.id), encrypting().map { it.id })

            // Nor does one after the owner rejected the plan: those documents were plain there before the save.
            service.reject(plan.id)
            val third = browser.put("/api/folders/settings", body.toString())
            assertEquals(HttpStatusCode.OK, third.status, third.bodyAsText())
            assertEquals(emptyList(), encrypting())
        }

    /** The Policies form as loaded, with `encryption` of the tier [id] as [allowed]. */
    private suspend fun OwnerBrowser.allowing(
        id: String,
        allowed: Boolean,
        confirm: Boolean = false,
    ): String {
        val answer = Json.parseToJsonElement(get("/api/policies").bodyAsText()).jsonObject
        return buildJsonObject {
            put("sha256", answer["sha256"]!!)
            put("confirm", confirm)
            putJsonArray("tiers") {
                answer["tiers"]!!.jsonArray.map { it.jsonObject }.forEach { tier ->
                    val own = tier["id"]!!.jsonPrimitive.content == id
                    add(JsonObject(if (own) tier + ("encryption" to JsonPrimitive(allowed)) else tier))
                }
            }
        }.toString()
    }

    @Test
    fun `a tier's encryption is allowed in the policies, and existing documents wait for a plan`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = signedInWith(laptop, vault)
            val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
            val before = policies.readText()

            // Without a tier that allows it, encryption cannot be turned on.
            val none = browser.put("/api/policies/form", browser.allowing("sealed", false))
            assertEquals(HttpStatusCode.OK, none.status, none.bodyAsText())
            assertEquals(before.replace("encryption: allow", "encryption: none"), policies.readText())
            val refused = browser.post("/api/encryption/setup", """{"recipient":"$recipient"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "No tier allows encryption")
            browser.put("/api/policies/form", browser.allowing("sealed", true))
            assertEquals(before, policies.readText())
            browser.turnOn(laptop)

            // For a tier clients get something of, it needs the owner's confirmation.
            val impact =
                browser.postJson("/api/policies/form/check", browser.allowing("ask", true)).jsonObject["encryption"]!!
            val change = impact.jsonArray.single().jsonObject
            assertEquals("ask", change["tier"]!!.jsonPrimitive.content)
            assertEquals("true", change["hides"]!!.jsonPrimitive.content)
            val count = change["documents"]!!.jsonPrimitive.content.toInt()
            assertTrue(count > 0)
            assertEquals(
                HttpStatusCode.Conflict,
                browser.put("/api/policies/form", browser.allowing("ask", true)).status,
            )
            val saved = browser.put("/api/policies/form", browser.allowing("ask", true, confirm = true))
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            assertContains(saved.bodyAsText(), "are in Ask now and not encrypted: a plan that encrypts them waits")
            val plan = service.pendingPlans().single { p -> p.ops.any { it is Encrypt } }
            assertEquals(count, plan.ops.size)
            assertTrue(service.snapshot!!.documents.none { it.encrypted }, "nothing is encrypted by the save")
            service.applyPlan(plan.id)
            assertEquals(count, service.snapshot!!.documents.count { it.encrypted })

            // No longer allowed: the documents stay encrypted until a plan with the owner's key.
            assertEquals(
                HttpStatusCode.Conflict,
                browser.put("/api/policies/form", browser.allowing("ask", false)).status,
            )
            val stopped = browser.put("/api/policies/form", browser.allowing("ask", false, confirm = true))
            assertContains(stopped.bodyAsText(), "a plan that decrypts them with your key waits")
            assertEquals(
                count,
                service
                    .pendingPlans()
                    .single { p -> p.ops.all { it is Decrypt } }
                    .ops.size,
            )
            assertEquals(count, service.snapshot!!.documents.count { it.encrypted })
        }

    @Test
    fun `a settings file that is not the one turned on encrypts nothing, and the owner hears of it`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = signedInWith(laptop, vault)
            browser.turnOn(laptop)
            pushes.clear()

            // Someone with the vault folder writes a key of their own into the file.
            val theirs = Age.recipientOf(Age.generateIdentity())
            val owners = settings.readText()
            settings.writeText(owners.replace(recipient, theirs))
            service.sync()
            val alert = pushes.single()
            assertEquals("chiro: encryption needs you", alert.first)
            assertContains(alert.second, "not the one chiro noted")
            assertTrue(alert.third)

            val view = browser.json("/api/encryption").jsonObject
            assertContains(view["problem"]!!.jsonPrimitive.content, "not the one chiro noted")
            val plan = browser.post("/api/encryption/plan", """{"kind":"settle"}""")
            assertEquals(HttpStatusCode.Conflict, plan.status, plan.bodyAsText())
            assertContains(plan.bodyAsText(), "not the one chiro noted")
            assertTrue(service.snapshot!!.documents.none { it.encrypted })

            // Who can unlock is not decided on their file either.
            val swapped = settings.readText()
            val wrap = Encryption.parse(swapped).passkeys.single()
            val stop = browser.delete("/api/encryption/passkeys/${wrap.credential}")
            assertEquals(HttpStatusCode.Conflict, stop.status, stop.bodyAsText())
            assertEquals(swapped, settings.readText())
            assertEquals(recipient, pin.read())

            // The owner's file back: it goes on.
            settings.writeText(owners)
            service.sync()
            assertNull(browser.json("/api/encryption").jsonObject["problem"]?.takeIf { it.toString() != "null" })
            assertEquals(HttpStatusCode.OK, browser.post("/api/encryption/plan", """{"kind":"settle"}""").status)
        }

    @Test
    fun `no second key beside documents encrypted to the first, and turning off forgets the noted key`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = signedInWith(laptop, vault)
            browser.turnOn(laptop)
            val id =
                service.snapshot!!
                    .documents
                    .first { it.meta.raw["sample"] == "doctor-letter-blood-test" }
                    .meta.id!!
            service.applyPlan(service.propose(listOf(Encrypt(id)), "user").id)

            // The file lost: a new key would leave that document to the recovery key alone.
            val owners = settings.readText()
            settings.deleteExisting()
            service.sync()
            val again =
                browser.post(
                    "/api/encryption/setup",
                    """{"recipient":"${Age.recipientOf(Age.generateIdentity())}"}""",
                )
            assertEquals(HttpStatusCode.Conflict, again.status, again.bodyAsText())
            assertContains(again.bodyAsText(), "encrypted to an earlier key")
            settings.writeText(owners)
            service.sync()

            // Decrypted and turned off: nothing is noted any more.
            val plain =
                Age.decrypt(
                    vault.resolve(service.snapshot!!.document(id)!!.path).toFile().readBytes(),
                    identity,
                )
            val decrypt = service.propose(listOf(chiro.core.plan.Decrypt(id)), "user")
            service.stageDecrypted(decrypt.id, id, plain.inputStream())
            service.applyPlan(decrypt.id)
            val off = browser.post("/api/encryption/off")
            assertEquals(HttpStatusCode.OK, off.status, off.bodyAsText())
            assertTrue(!settings.exists())
            assertNull(pin.read())
        }
}
