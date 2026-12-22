package chiro.server

import chiro.core.encryption.Encryption
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkeys
import chiro.core.service.VaultService
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Encryption of the last tier through the owner API, with the WebAuthn touch a browser gives. */
class EncryptionApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-encryption-api")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val store = Passkeys.of(vault)
    private val origin = "http://localhost"
    private val settings = vault.resolve("00-09 System/01 Chiro/${Encryption.FILE}")

    /** The key the owner's browser makes. The server gets its public half and nothing else. */
    private val identity = Age.generateIdentity()
    private val recipient = Age.recipientOf(identity)
    private val salt = "S".repeat(43)

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private class Browser(
        val client: HttpClient,
        val csrf: String,
    ) {
        suspend fun get(path: String): HttpResponse = client.get(path)

        suspend fun post(
            path: String,
            body: JsonObject = buildJsonObject {},
        ): HttpResponse =
            client.post(path) {
                contentType(ContentType.Application.Json)
                header("X-Chiro-CSRF", csrf)
                setBody(body.toString())
            }

        suspend fun json(path: String): JsonObject = get(path).json()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    /** A browser signed in with [authenticator], enrolled through a link from the server's shell or signed in. */
    private suspend fun ApplicationTestBuilder.browser(
        authenticator: SoftAuthenticator,
        name: String? = "Laptop",
    ): Browser {
        val client =
            createClient {
                install(HttpCookies)
                followRedirects = false
            }

        suspend fun send(
            path: String,
            body: JsonObject,
        ): HttpResponse =
            client.post(path) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        if (name != null) {
            val code = store.enrollCode(name)
            val o = send("/api/passkeys/enroll/options", buildJsonObject { put("code", code) }).json()
            val done =
                send(
                    "/api/passkeys/enroll",
                    buildJsonObject {
                        put("ceremony", o.text("ceremony"))
                        put("code", code)
                        put("credential", authenticator.create(o["publicKey"]!!.jsonObject))
                    },
                )
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
        } else {
            val o = send("/api/passkeys/login/options", buildJsonObject {}).json()
            val done =
                send(
                    "/api/passkeys/login",
                    buildJsonObject {
                        put("ceremony", o.text("ceremony"))
                        put("credential", authenticator.get(o["publicKey"]!!.jsonObject))
                    },
                )
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
        }
        return Browser(client, client.get("/api/session").json().text("csrf"))
    }

    /** What the browser sends to turn encryption on, after [authenticator]'s touch. */
    private fun finish(
        start: JsonObject,
        authenticator: SoftAuthenticator,
        probe: ByteArray = Age.decrypt(B64.decode(start.text("probe")), identity),
        wrap: Boolean = true,
    ): JsonObject =
        buildJsonObject {
            put("credential", authenticator.get(start["publicKey"]!!.jsonObject))
            put("probe", B64E.encodeToString(probe))
            put("prfSalt", salt)
            if (wrap) {
                putJsonObject("wrap") {
                    put("nonce", "bm9uY2Vub25jZW5v")
                    put("wrapped", "d3JhcHBlZC1rZXktYnl0ZXM")
                }
            }
        }

    private suspend fun Browser.turnOn(authenticator: SoftAuthenticator): JsonObject {
        val start = post("/api/encryption/setup", buildJsonObject { put("recipient", recipient) }).json()
        val done = post("/api/encryption/setup/${start.text("setup")}", finish(start, authenticator))
        assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
        return done.json()
    }

    private fun sealedPdf(): String =
        service.snapshot!!
            .documents
            .first { it.meta.raw["sample"] == "doctor-letter-blood-test" }
            .meta.id!!

    @Test
    fun `off by default, and the page says what would be encrypted`() =
        testApplication {
            start()
            val browser = browser(SoftAuthenticator(origin))
            val view = browser.json("/api/encryption")
            assertEquals("false", view.text("enabled"))
            assertEquals(listOf("sealed"), view["tiers"]!!.jsonArray.map { it.jsonObject.text("id") })
            assertTrue(view.text("inTiers").toInt() > 0)
            assertEquals("0", view.text("encrypted"))
            assertEquals("localhost", view.text("rpId"))
            assertFalse(settings.exists())
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/encryption/off").status)
            val nothing = browser.post("/api/encryption/plan", buildJsonObject { put("kind", "settle") })
            assertEquals(HttpStatusCode.Conflict, nothing.status, "off: no plan encrypts anything")
        }

    @Test
    fun `turning on takes a passkey's touch and a key that opens what the server encrypts`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = browser(laptop)
            val begin = buildJsonObject { put("recipient", recipient) }
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/encryption/setup", buildJsonObject { put("recipient", "age1notakey") }).status,
            )

            // A key that does not open the probe: nothing is turned on, and the step is spent.
            val wrong = browser.post("/api/encryption/setup", begin).json()
            val refused =
                browser.post(
                    "/api/encryption/setup/${wrong.text("setup")}",
                    finish(wrong, laptop, probe = ByteArray(32)),
                )
            assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/encryption/setup/${wrong.text("setup")}", finish(wrong, laptop)).status,
            )

            // A session alone is not enough: an assertion of a passkey chiro does not know.
            val stolen = browser.post("/api/encryption/setup", begin).json()
            val stranger = SoftAuthenticator(origin)
            val forged =
                buildJsonObject {
                    put(
                        "credential",
                        stranger.get(
                            buildJsonObject { put("challenge", stolen["publicKey"]!!.jsonObject.text("challenge")) },
                        ),
                    )
                    put("probe", B64E.encodeToString(Age.decrypt(B64.decode(stolen.text("probe")), identity)))
                    put("prfSalt", salt)
                }
            assertEquals(
                HttpStatusCode.Unauthorized,
                browser.post("/api/encryption/setup/${stolen.text("setup")}", forged).status,
            )

            // Nor does another session finish what this one began.
            val other = browser(laptop, name = null)
            val mine = browser.post("/api/encryption/setup", begin).json()
            assertEquals(
                HttpStatusCode.Conflict,
                other.post("/api/encryption/setup/${mine.text("setup")}", finish(mine, laptop)).status,
            )
            assertFalse(settings.exists(), "nothing was turned on by any of these")

            val view = browser.turnOn(laptop)
            assertEquals("true", view.text("enabled"))
            assertEquals(recipient, view.text("recipient"))
            assertEquals(salt, view.text("prfSalt"))
            val wrap = view["wraps"]!!.jsonArray.single().jsonObject
            assertEquals("Laptop", wrap.text("name"))
            assertEquals("true", wrap.text("here"))
            assertEquals(
                "true",
                view["passkeys"]!!
                    .jsonArray
                    .single()
                    .jsonObject
                    .text("unlocks"),
            )

            val written = Encryption.parse(settings.readText())
            assertEquals(recipient, written.recipient)
            assertEquals("localhost", written.passkeys.single().rp)
            assertFalse(settings.readText().contains("AGE-SECRET-KEY"), "the private key is not on the server")
            assertEquals(
                listOf("on"),
                service
                    .journal()!!
                    .read()
                    .filter { it.type == JournalEvent.ENCRYPTION_CHANGED }
                    .map { it.change },
            )
            assertTrue(
                service
                    .audit()!!
                    .read()
                    .any { it.tool == "encryption" && it.decision == "on" },
            )
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/encryption/setup", begin).status, "on already")
        }

    @Test
    fun `the last tier is encrypted by a plan, served as it is, and decrypted only with the owner's file`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = browser(laptop)
            val view = browser.turnOn(laptop)
            val waiting = view.text("plain").toInt()
            assertEquals(view.text("inTiers").toInt(), waiting)
            val id = sealedPdf()
            val plain = vault.resolve(service.snapshot!!.document(id)!!.path).readBytes()

            val plan = browser.post("/api/encryption/plan", buildJsonObject { put("kind", "settle") }).json()
            assertEquals(waiting, plan["ops"]!!.jsonArray.size)
            assertTrue(plan["ops"]!!.jsonArray.all { it.jsonObject.text("op") == "encrypt" })
            assertEquals("false", plan.text("needsKey"))
            val applied = browser.post("/api/plans/${plan.text("id")}/apply")
            assertEquals(HttpStatusCode.OK, applied.status, applied.bodyAsText())
            val after = browser.json("/api/encryption")
            assertEquals("0", after.text("plain"))
            assertEquals(waiting.toString(), after.text("encrypted"))

            val detail = browser.json("/api/documents/$id")
            assertEquals("true", detail["doc"]!!.jsonObject.text("encrypted"))
            assertEquals("pdf", detail.text("media"), "shown as what it was, once the browser decrypted it")
            assertEquals("Arztbrief Blutbild", detail["doc"]!!.jsonObject.text("title"))
            val file = browser.get("/api/documents/$id/file")
            assertEquals(HttpStatusCode.OK, file.status)
            assertEquals(ContentType.Application.OctetStream, file.contentType()?.withoutParameters())
            assertContains(file.headers[HttpHeaders.ContentDisposition].orEmpty(), "attachment")
            val cipher = file.bodyAsBytes()
            assertTrue(String(cipher, 0, 22, Charsets.US_ASCII).startsWith("age-encryption.org/v1"))
            assertContentEquals(plain, Age.decrypt(cipher, identity))
            assertEquals(HttpStatusCode.NotFound, browser.get("/api/documents/$id/thumbnail").status)
            assertEquals(HttpStatusCode.BadRequest, browser.get("/api/documents/$id/pages").status)

            // Off only once nothing is encrypted.
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/encryption/off").status)

            val decrypt = browser.post("/api/encryption/plan", buildJsonObject { put("kind", "decrypt") }).json()
            val planId = decrypt.text("id")
            assertEquals("true", decrypt.text("needsKey"))
            assertTrue(decrypt["risks"]!!.jsonArray.isNotEmpty())
            val early = browser.post("/api/plans/$planId/apply")
            assertEquals(HttpStatusCode.Conflict, early.status)
            assertContains(early.bodyAsText(), "web app")
            assertEquals(HttpStatusCode.OK, browser.post("/api/plans/apply-mine").status)
            assertEquals(
                waiting.toString(),
                browser.json("/api/encryption").text("encrypted"),
                "apply-all leaves it alone",
            )

            suspend fun hand(
                doc: String,
                bytes: ByteArray,
            ): HttpResponse =
                browser.client.put("/api/plans/$planId/decrypted/$doc") {
                    contentType(ContentType.Application.OctetStream)
                    header("X-Chiro-CSRF", browser.csrf)
                    setBody(bytes)
                }
            assertEquals(HttpStatusCode.Conflict, hand(id, "something else".toByteArray()).status)
            for (op in decrypt["ops"]!!.jsonArray) {
                val doc = op.jsonObject.text("doc")
                val encrypted = browser.get("/api/documents/$doc/file").bodyAsBytes()
                val handed = hand(doc, Age.decrypt(encrypted, identity))
                assertEquals(HttpStatusCode.OK, handed.status, handed.bodyAsText())
            }
            val ready = browser.json("/api/plans/$planId")
            assertEquals("false", ready.text("needsKey"))
            assertTrue(ready["ops"]!!.jsonArray.all { it.jsonObject.text("staged") == "true" })
            val done = browser.post("/api/plans/$planId/apply")
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
            assertContentEquals(plain, vault.resolve(service.snapshot!!.document(id)!!.path).readBytes())
            assertFalse(vault.resolve(".chiro/decrypt").resolve(planId).exists())

            val off = browser.post("/api/encryption/off")
            assertEquals(HttpStatusCode.OK, off.status, off.bodyAsText())
            assertFalse(settings.exists())
            assertEquals("false", browser.json("/api/encryption").text("enabled"))
        }

    @Test
    fun `a stolen session gets no passkey of its own, and a touch counts for its own step only`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val thief = SoftAuthenticator(origin)
            val browser = browser(laptop)

            // The way to an own key would be an own passkey: the session alone makes none, here or by a link.
            assertEquals(
                HttpStatusCode.PreconditionRequired,
                browser.post("/api/passkeys/register/options", buildJsonObject {}).status,
            )
            assertEquals(
                HttpStatusCode.PreconditionRequired,
                browser.post("/api/passkeys/link", buildJsonObject { put("name", "Mine now") }).status,
            )
            val asked =
                browser.post("/api/passkeys/confirm/options", buildJsonObject { put("purpose", "add") }).json()
            val forged =
                buildJsonObject {
                    putJsonObject("confirm") {
                        put("ceremony", asked.text("ceremony"))
                        put(
                            "credential",
                            thief.get(
                                buildJsonObject { put("challenge", asked["publicKey"]!!.jsonObject.text("challenge")) },
                            ),
                        )
                    }
                }
            assertEquals(
                HttpStatusCode.Unauthorized,
                browser.post("/api/passkeys/register/options", forged).status,
            )
            assertEquals(1, store.all().size)

            // A touch asked for one step takes no other: adding a passkey is not turning encryption on,
            // and neither is letting a passkey unlock.
            suspend fun touched(purpose: String): JsonObject {
                val o =
                    browser
                        .post(
                            "/api/passkeys/confirm/options",
                            buildJsonObject { put("purpose", purpose) },
                        ).json()
                return buildJsonObject {
                    put("ceremony", o.text("ceremony"))
                    put("credential", laptop.get(o["publicKey"]!!.jsonObject))
                }
            }
            browser.turnOn(laptop)
            val stop =
                browser.client.delete("/api/encryption/passkeys/${store.all().single().id}") {
                    header("X-Chiro-CSRF", browser.csrf)
                }
            assertEquals(HttpStatusCode.OK, stop.status, stop.bodyAsText())
            val forAdding = touched("add")
            val wrongStep =
                browser.post(
                    "/api/encryption/passkeys",
                    buildJsonObject {
                        put("ceremony", forAdding.text("ceremony"))
                        put("credential", forAdding["credential"]!!)
                        put("nonce", "bm9uY2Vub25jZW5v")
                        put("wrapped", "d3JhcHBlZC1rZXktYnl0ZXM")
                    },
                )
            assertEquals(HttpStatusCode.Conflict, wrongStep.status, wrongStep.bodyAsText())
            val forUnlocking = browser.post("/api/encryption/passkeys/options", buildJsonObject {}).json()
            val otherStep =
                browser.post(
                    "/api/passkeys/register/options",
                    buildJsonObject {
                        putJsonObject("confirm") {
                            put("ceremony", forUnlocking.text("ceremony"))
                            put("credential", laptop.get(forUnlocking["publicKey"]!!.jsonObject))
                        }
                    },
                )
            assertEquals(HttpStatusCode.Conflict, otherStep.status, otherStep.bodyAsText())
            assertTrue(Encryption.parse(settings.readText()).passkeys.isEmpty())

            // What a passkey's PRF extension gives never belongs in a request: an answer that carries it is refused.
            val o = browser.post("/api/encryption/passkeys/options", buildJsonObject {}).json()
            val answer = laptop.get(o["publicKey"]!!.jsonObject)
            val leaking =
                JsonObject(
                    answer +
                        (
                            "clientExtensionResults" to
                                buildJsonObject {
                                    putJsonObject("prf") { putJsonObject("results") { put("first", "c2VjcmV0") } }
                                }
                        ),
                )
            val refused =
                browser.post(
                    "/api/encryption/passkeys",
                    buildJsonObject {
                        put("ceremony", o.text("ceremony"))
                        put("credential", leaking)
                        put("nonce", "bm9uY2Vub25jZW5v")
                        put("wrapped", "d3JhcHBlZC1rZXktYnl0ZXM")
                    },
                )
            assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
            assertContains(refused.bodyAsText(), "must stay in the browser")
        }

    @Test
    fun `a passkey is let in once, and one that is removed can no longer unlock`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val phone = SoftAuthenticator(origin)
            val browser = browser(laptop)
            browser.turnOn(laptop)
            browser(phone, name = "Phone")
            val view = browser.json("/api/encryption")
            val second =
                view["passkeys"]!!
                    .jsonArray
                    .map { it.jsonObject }
                    .single { it.text("name") == "Phone" }
            assertEquals("false", second.text("unlocks"))

            // What the browser sends to let a passkey in: that passkey's answer to chiro's challenge, and the wrap.
            suspend fun letIn(
                with: SoftAuthenticator,
                answerTo: JsonObject? = null,
                offered: Boolean = true,
            ): HttpResponse {
                val o = answerTo ?: browser.post("/api/encryption/passkeys/options", buildJsonObject {}).json()
                val publicKey = o["publicKey"]!!.jsonObject
                // A browser offers only the server's passkeys; a forged answer does not ask the browser.
                val asked =
                    if (offered) {
                        publicKey
                    } else {
                        buildJsonObject {
                            put(
                                "challenge",
                                publicKey.text("challenge"),
                            )
                        }
                    }
                return browser.post(
                    "/api/encryption/passkeys",
                    buildJsonObject {
                        put("ceremony", o.text("ceremony"))
                        put("credential", with.get(asked))
                        put("nonce", "cGhvbmUtbm9uY2Vz")
                        put("wrapped", "cGhvbmUtd3JhcHBlZC1rZXk")
                    },
                )
            }

            // A session alone lets no one in: without the passkey's own answer there is no wrap.
            val bare =
                browser.post(
                    "/api/encryption/passkeys",
                    buildJsonObject {
                        put("credential", second.text("credential"))
                        put("nonce", "cGhvbmUtbm9uY2Vz")
                        put("wrapped", "cGhvbmUtd3JhcHBlZC1rZXk")
                    },
                )
            assertEquals(HttpStatusCode.BadRequest, bare.status, bare.bodyAsText())
            // Nor does a passkey this chiro does not know, or an answer to another session's challenge.
            assertEquals(HttpStatusCode.Unauthorized, letIn(SoftAuthenticator(origin), offered = false).status)
            val elsewhere = browser(phone, name = null)
            val theirs = elsewhere.post("/api/encryption/passkeys/options", buildJsonObject {}).json()
            assertEquals(HttpStatusCode.Conflict, letIn(phone, answerTo = theirs).status)
            assertEquals(1, Encryption.parse(settings.readText()).passkeys.size)

            val added = letIn(phone)
            assertEquals(HttpStatusCode.OK, added.status, added.bodyAsText())
            val wraps = Encryption.parse(settings.readText()).passkeys
            assertEquals(listOf("Laptop", "Phone"), wraps.map { it.name })
            assertEquals(second.text("credential"), wraps.last().credential)
            assertEquals(HttpStatusCode.Conflict, letIn(phone).status, "never replaced")

            // Removed on the Passkeys page: its wrap goes with it.
            val removed =
                browser.client.delete(
                    "/api/passkeys/${second.text("credential").take(12)}",
                ) { header("X-Chiro-CSRF", browser.csrf) }
            assertEquals(HttpStatusCode.OK, removed.status, removed.bodyAsText())
            assertEquals(listOf("Laptop"), Encryption.parse(settings.readText()).passkeys.map { it.name })

            // "Stop unlocking" keeps the passkey and drops its wrap.
            val first =
                Encryption
                    .parse(settings.readText())
                    .passkeys
                    .single()
                    .credential
            val stopped =
                browser.client.delete(
                    "/api/encryption/passkeys/$first",
                ) { header("X-Chiro-CSRF", browser.csrf) }
            assertEquals(HttpStatusCode.OK, stopped.status, stopped.bodyAsText())
            assertTrue(Encryption.parse(settings.readText()).passkeys.isEmpty())
            assertEquals(1, store.all().size)
            assertEquals(
                listOf("on", "passkey added Phone", "passkey removed Phone", "passkey removed Laptop"),
                service
                    .journal()!!
                    .read()
                    .filter { it.type == JournalEvent.ENCRYPTION_CHANGED }
                    .map { it.change },
            )
        }

    private companion object {
        val B64: Base64.Decoder = Base64.getUrlDecoder()
        val B64E: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

        suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        fun JsonObject.text(key: String): String = this[key]!!.jsonPrimitive.content
    }
}
