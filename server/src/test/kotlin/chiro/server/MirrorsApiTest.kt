package chiro.server

import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Mirrors page's API: status, the text of mirrors.yaml, confirming a mirror that gets more. */
class MirrorsApiTest {
    private val root = createTempDirectory("chiro-mirrors-api")
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val mirrors: Path = root.resolve("mirrors")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.start(
        place: Path?,
        offline: Boolean = false,
        data: Path? = null,
    ) {
        val service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                mirrorsRoot = place,
                data = data,
                environment = Environment.of(mapOf("CHIRO_OFFLINE_PREVIEW" to if (offline) "on" else "off")),
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
            )
        }
        startApplication()
    }

    @Test
    fun `the page shows each mirror, and a change that carries more needs the owner's word`() =
        testApplication {
            start(mirrors)
            val owner = signedIn(vault)
            var view = owner.json("/api/mirrors").obj
            assertEquals("true", view.str("available"))
            val names = view["mirrors"]!!.jsonArray.map { it.str("name") }
            assertEquals(listOf("pcloud", "syncthing-laptop"), names)
            val laptop = view["mirrors"]!!.jsonArray.single { it.str("name") == "syncthing-laptop" }.obj
            assertTrue(laptop.str("documents")!!.toInt() > 0)
            assertEquals(mirrors.resolve("syncthing-laptop").toString(), laptop.str("folder"))

            val text = view.str("text")!!
            val sha = view.str("sha256")!!
            // A looser limit is refused until confirmed, and journalled once saved.
            val looser = text.replace("tier_limit: open", "tier_limit: redacted")

            fun body(
                t: String,
                confirm: Boolean,
            ) = buildJsonObject {
                put("text", t)
                put("expected", sha)
                put("confirm", confirm)
            }.toString()
            val refused = owner.put("/api/mirrors", body(looser, false))
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "pcloud")
            assertEquals(HttpStatusCode.OK, owner.put("/api/mirrors", body(looser, true)).status)
            assertContains(vault.resolve("00-09 System/01 Chiro/mirrors.yaml").readText(), "tier_limit: redacted")
            val journal =
                vault
                    .resolve("00-09 System/01 Chiro/journal")
                    .toFile()
                    .listFiles()!!
                    .single()
                    .readText()
            assertContains(journal, "\"type\":\"mirror.changed\",\"by\":\"user\"")

            // A stale hash, and a file the schema refuses, are refused.
            assertEquals(HttpStatusCode.Conflict, owner.put("/api/mirrors", body(looser, true)).status)
            view = owner.json("/api/mirrors").obj
            val fresh = view.str("sha256")!!
            val bad =
                buildJsonObject {
                    put("text", "chiro: 0\nmirrors:\n  - name: Bad Name\n")
                    put("expected", fresh)
                    put("confirm", true)
                }.toString()
            assertEquals(HttpStatusCode.BadRequest, owner.put("/api/mirrors", bad).status)

            // Nothing waits, so nothing to resume.
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/pcloud/resume").status)
        }

    @Test
    fun `the form adds, changes and retires mirrors, line by line, and asks before one carries more`() =
        testApplication {
            start(mirrors)
            val owner = signedIn(vault)
            val view = owner.json("/api/mirrors").obj
            assertEquals(listOf("open", "redacted", "ask"), view["tiers"]!!.jsonArray.map { it.str("id") })
            assertTrue(view["areas"]!!.jsonArray.map { it.str("number") }.containsAll(listOf("10-19", "50-59")))
            assertFalse(view["areas"]!!.jsonArray.any { it.str("number") == "00-09" })

            // A new mirror carries more: confirmed.
            val form = """{"name":"tablet","tierLimit":"open","areas":["10-19"],"syncTool":"Syncthing"}"""
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/entries", form).status)
            owner.postJson("/api/mirrors/entries", form.dropLast(1) + ""","confirm":true}""")
            val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
            assertContains(yaml.readText(), "name: tablet")
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("tablet", "Tablet!")).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("10-19", "00-09")).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("open", "sealed")).status,
            )

            // Looser needs the word, narrower does not.
            val looser = """{"tierLimit":"ask","areas":null,"active":true}"""
            assertEquals(HttpStatusCode.Conflict, owner.put("/api/mirrors/entries/tablet", looser).status)
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        looser.dropLast(1) + ""","confirm":true}""",
                    ).status,
            )
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        """{"tierLimit":"open","areas":["10-19"],"active":false}""",
                    ).status,
            )
            val tablet =
                chiro.core.mirror.MirrorRegistry
                    .parse(yaml.readText())
                    .find("tablet")!!
            assertEquals(false, tablet.active)
            assertEquals(listOf("10-19"), tablet.areas)
            assertFalse(tablet.writeBack)

            // Write-back: on in the form, without a second click; nothing to answer while nothing waits.
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        """{"tierLimit":"open","areas":["10-19"],"active":false,"writeBack":true}""",
                    ).status,
            )
            assertContains(yaml.readText(), "write_back: true")
            val shown =
                owner
                    .json("/api/mirrors")
                    .obj["mirrors"]!!
                    .jsonArray
                    .single { it.str("name") == "tablet" }
                    .obj
            assertEquals("true", shown.str("writeBack"))
            assertEquals(
                HttpStatusCode.Conflict,
                owner.post("/api/mirrors/tablet/device", """{"plans":true}""").status,
            )

            owner.postJson("/api/mirrors/entries/tablet/retire")
            assertTrue(
                chiro.core.mirror.MirrorRegistry
                    .parse(yaml.readText())
                    .find("tablet")!!
                    .revoked != null,
            )
            val journal =
                vault
                    .resolve("00-09 System/01 Chiro/journal")
                    .toFile()
                    .listFiles()!!
                    .single()
                    .readText()
            assertContains(journal, "added tablet")
            assertContains(journal, "tablet: tier_limit open -> ask, areas")
            assertContains(journal, "tablet: write_back false -> true")
            assertContains(journal, "retired tablet")
            // The sample's own entries and keys are untouched.
            assertContains(yaml.readText(), "name: syncthing-laptop")
        }

    @Test
    fun `without a place for mirrors the page says so, and nothing is written`() =
        testApplication {
            start(null)
            val owner = signedIn(vault)
            val view = owner.json("/api/mirrors").obj
            assertEquals("false", view.str("available"))
            assertEquals("false", view.str("offlinePreview"))
            assertEquals(HttpStatusCode.NotFound, owner.get("/api/device-mirrors/test-passkey").status)
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/pcloud/resume").status)
            assertFalse(mirrors.exists())
        }

    @Test
    fun `offline test offers enrolled passkeys and defaults to the current session passkey`() =
        testApplication {
            start(null, offline = true)
            val path = "/api/device-mirrors/test-passkey"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            val owner = signedIn(vault)
            val first = owner.json(path).str("credential")!!
            val second = signedIn(vault).json(path).str("credential")!!
            assertTrue(first != second)
            val response = owner.get(path)
            assertEquals("no-store", response.headers["Cache-Control"])
            val result = OwnerBrowser.parsed(response).obj
            assertEquals("localhost", result.str("rpId"))
            assertEquals(first, result.str("credential"))
            val options = result["passkeys"]!!.jsonArray
            assertEquals(setOf(first, second), options.map { it.str("credential")!! }.toSet())
            for (option in options) {
                assertEquals(setOf("credential", "name", "unlocks"), option.obj.keys)
                assertEquals("Test passkey", option.str("name"))
            }
        }

    @Test
    fun `offline preview requires the owner and returns counts even without a folder root`() =
        testApplication {
            start(null, offline = true)
            val path = "/api/device-mirrors/preview"
            val tiers = """["open","redacted","ask"]"""
            val body = """{"areas":["10-19","50-59"],"tierLimit":"ask","originals":true,"tiers":$tiers}"""
            assertEquals(HttpStatusCode.Unauthorized, client.post(path).status)
            val owner = signedIn(vault)
            val view = owner.json("/api/mirrors").obj
            assertEquals("true", view.str("offlinePreview"))
            assertTrue(view["tiers"]!!.jsonArray.isNotEmpty())
            assertTrue(view["areas"]!!.jsonArray.isNotEmpty())
            assertEquals(HttpStatusCode.Forbidden, owner.client.post(path).status)
            val foreign =
                owner.client.post(path) {
                    header("Origin", "https://other.invalid")
                    header("X-Chiro-CSRF", owner.csrf)
                }
            assertEquals(HttpStatusCode.Forbidden, foreign.status)
            val response = owner.post(path, body)
            assertEquals("no-store", response.headers["Cache-Control"])
            val full = OwnerBrowser.parsed(response).obj
            assertEquals(setOf("documents", "originals", "originalBytes", "unavailable", "encrypted"), full.keys)
            assertTrue(full.str("originalBytes")!!.toLong() > 0)
            assertEquals(full.str("documents"), full.str("originals"))
            val catalog = owner.postJson(path, body.replace("true", "false")).obj
            assertEquals(full.str("documents"), catalog.str("documents"))
            assertEquals("0", catalog.str("originalBytes"))
            assertEquals("0", catalog.str("originals"))
            for (bad in listOf(
                body.replace("ask", "unknown"),
                body.replace("10-19", "00-09"),
            )) {
                assertEquals(HttpStatusCode.BadRequest, owner.post(path, bad).status)
            }
            // The last tier waits until the policies allow it.
            assertEquals(HttpStatusCode.Conflict, owner.post(path, body.replace("ask", "sealed")).status)
            val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
            policies.writeText("broken: [")
            assertEquals(HttpStatusCode.Conflict, owner.post(path, body).status)
            assertEquals("broken: [", policies.readText())
            assertFalse(mirrors.exists())
        }

    @Test
    fun `device changes require both the installation and a fresh passkey for this selection`() =
        testApplication {
            val data = root.resolve("data").createDirectories()
            start(null, offline = true, data = data)
            val path = "/api/device-mirrors"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            val auth = SoftAuthenticator("http://localhost")
            val owner = signedInWith(auth, vault, data = data)
            assertEquals("true", owner.json("/api/session").str("offlinePreview"))
            assertEquals(HttpStatusCode.Forbidden, owner.client.post(path).status)
            val id = UUID.randomUUID().toString()
            val generator =
                KeyPairGenerator
                    .getInstance(
                        "EC",
                    ).apply { initialize(ECGenParameterSpec("secp256r1")) }
            var keys = generator.generateKeyPair()
            val b64 = Base64.getUrlEncoder().withoutPadding()
            val key = b64.encodeToString(keys.public.encoded)
            val tiers = """["open","redacted","ask"]"""
            val scope = """{"areas":["10-19"],"tierLimit":"open","originals":false,"tiers":["open"]}"""
            val change = """{"id":"$id","name":"Phone","scope":$scope,"version":0,"publicKey":"$key"}"""

            suspend fun signed(json: String): String {
                val requested = owner.postJson("$path/options", json)
                val options = requested.obj["options"]!!
                val binding = requested.obj["vault"]
                val bound = if ("\"vault\"" in json) json else json.dropLast(1) + ",\"vault\":$binding}"
                val ceremony = options.str("ceremony")!!
                val assertion = auth.get(options.obj["publicKey"]!!.obj)
                val signature = Signature.getInstance("SHA256withECDSAinP1363Format")
                signature.initSign(keys.private)
                signature.update("chiro device v1 $ceremony".toByteArray())
                val proof = b64.encodeToString(signature.sign())
                val confirm = """{"ceremony":"$ceremony","credential":$assertion}"""
                return """{"change":$bound,"confirm":$confirm,"proof":"$proof"}"""
            }

            val wrong = signed(change).replace("\"proof\":\"", "\"proof\":\"X")
            assertEquals(HttpStatusCode.Forbidden, owner.post(path, wrong).status)
            val changed = signed(change).replace("open", "ask")
            assertEquals(HttpStatusCode.Conflict, owner.post(path, changed).status)
            assertEquals(HttpStatusCode.Conflict, owner.post(path, signed(change.replace("open", "sealed"))).status)
            assertTrue(
                owner
                    .json(path)
                    .obj["devices"]!!
                    .jsonArray
                    .isEmpty(),
            )
            val body = signed(change)
            assertEquals("1", owner.postJson(path, body).str("version"))
            assertEquals(HttpStatusCode.Conflict, owner.post(path, body).status)
            val listing = owner.json(path)
            val binding = listing.str("vault")!!
            assertFalse(listing.toString().contains(key))
            assertEquals(
                id,
                listing.obj["devices"]!!
                    .jsonArray
                    .single()
                    .str("id"),
            )
            val wider = scope.replace("\"tierLimit\":\"open\"", "\"tierLimit\":\"ask\"").replace("[\"open\"]", tiers)
            val update = change.replace("\"version\":0", "\"version\":1,\"vault\":\"$binding\"").replace(scope, wider)
            assertEquals(HttpStatusCode.OK, owner.put("$path/$id", signed(update)).status)
            assertEquals(HttpStatusCode.Conflict, owner.put("$path/$id", signed(update)).status)
            val initialKeys = keys
            keys = generator.generateKeyPair()
            val replacement = b64.encodeToString(keys.public.encoded)
            val different = update.replace(key, replacement).replace("\"version\":1", "\"version\":2")
            assertEquals(HttpStatusCode.Conflict, owner.put("$path/$id", signed(different)).status)
            keys = initialKeys
            val retire = "$path/$id/retire"
            assertEquals(HttpStatusCode.Conflict, owner.post(retire, """{"version":1}""").status)
            assertEquals("3", owner.postJson(retire, """{"version":2}""").str("version"))
            assertEquals(HttpStatusCode.Conflict, owner.post(path, signed(change)).status)
            keys = generator.generateKeyPair()
            val newId = UUID.randomUUID().toString()
            val second = change.replace(key, b64.encodeToString(keys.public.encoded)).replace(id, newId)
            assertEquals("1", owner.postJson(path, signed(second)).str("version"))
            val file = data.resolve("device-mirrors.json")
            val pending = signed(second.replace("\"version\":0", "\"version\":1,\"vault\":\"$binding\""))
            java.nio.file.Files
                .move(file, data.resolve("previous.json"))
            assertEquals(null, owner.json(path).str("vault"))
            assertEquals(HttpStatusCode.Conflict, owner.put("$path/$newId", pending).status)
            assertFalse(file.exists())
            file.writeText("unreadable")
            assertEquals(HttpStatusCode.Conflict, owner.get(path).status)
            assertEquals("unreadable", file.readText())
        }
}
