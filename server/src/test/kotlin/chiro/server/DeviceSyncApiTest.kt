package chiro.server

import chiro.core.config.Environment
import chiro.core.encryption.Encryption
import chiro.core.encryption.PasskeyWrap
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What a registered installation may fetch, and what ends it. */
class DeviceSyncApiTest {
    private val root = createTempDirectory("chiro-device-sync")
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val data = root.resolve("data").createDirectories()
    private val service = VaultService(vault)
    private val base = "/api/device-mirrors"
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private inner class Installation(
        val owner: OwnerBrowser,
        val auth: SoftAuthenticator,
    ) {
        val id: String = UUID.randomUUID().toString()
        val keys: KeyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        var binding = ""
        var version = 0L
        var proof = ""

        fun sign(
            text: String,
            with: KeyPair = keys,
        ): String {
            val signature = Signature.getInstance("SHA256withECDSAinP1363Format")
            signature.initSign(with.private)
            signature.update(text.toByteArray())
            return b64.encodeToString(signature.sign())
        }

        suspend fun save(
            areas: String,
            tier: String,
            originals: Boolean,
            tiers: List<String> = listOf("open", "redacted", "ask").let { it.take(it.indexOf(tier) + 1) },
        ) {
            val key = b64.encodeToString(keys.public.encoded)
            val bound = if (version == 0L) "" else ",\"vault\":\"$binding\""
            val scope = """{"areas":[$areas],"tierLimit":"$tier","originals":$originals,"tiers":[${tiers.joinToString {
                "\"$it\""
            }}]}"""
            val change =
                """{"id":"$id","name":"Phone","scope":$scope,"version":$version,"publicKey":"$key"$bound}"""
            val asked = owner.postJson("$base/options", change).obj
            binding = asked.str("vault")!!
            val options = asked["options"]!!.obj
            val ceremony = options.str("ceremony")!!
            val signed = if (version == 0L) change.dropLast(1) + ",\"vault\":\"$binding\"}" else change
            val confirm = """{"ceremony":"$ceremony","credential":${auth.get(options["publicKey"]!!.obj)}}"""
            val body = """{"change":$signed,"confirm":$confirm,"proof":"${sign("chiro device v1 $ceremony")}"}"""
            val saved = if (version == 0L) owner.post(base, body) else owner.put("$base/$id", body)
            version = OwnerBrowser.parsed(saved).str("version")!!.toLong()
        }

        suspend fun challenge(): String = owner.postJson("$base/$id/challenge").str("challenge")!!

        suspend fun answer(
            challenge: String,
            signature: String = sign("chiro device sync v1 $binding $id $challenge"),
        ): HttpResponse = owner.post("$base/$id/proof", """{"challenge":"$challenge","signature":"$signature"}""")

        suspend fun prove() {
            proof = OwnerBrowser.parsed(answer(challenge())).str("proof")!!
        }

        suspend fun fetch(path: String): HttpResponse =
            owner.client.get("$base/$id/$path") { header("X-Chiro-Device-Proof", proof) }

        suspend fun manifest(): JsonObject = OwnerBrowser.parsed(fetch("manifest")).obj

        suspend fun file(document: JsonElement): HttpResponse =
            fetch("files/${document.str("id")}?sha256=${document.str("sha256")}")

        suspend fun ack(
            generation: String,
            kept: Boolean? = null,
        ): HttpResponse =
            owner.client.post("$base/$id/ack") {
                contentType(ContentType.Application.Json)
                header("X-Chiro-CSRF", owner.csrf)
                header("X-Chiro-Device-Proof", proof)
                setBody("""{"generation":"$generation"${kept?.let { ",\"kept\":$it" }.orEmpty()}}""")
            }
    }

    private val JsonObject.documents get() = this["documents"]!!.jsonArray

    private suspend fun ApplicationTestBuilder.installation(): Installation {
        service.sync()
        application {
            chiroModule(
                service,
                data = data,
                environment = Environment.of(mapOf("CHIRO_OFFLINE_PREVIEW" to "on")),
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
            )
        }
        val auth = SoftAuthenticator("http://localhost")
        return Installation(signedInWith(auth, vault, data = data), auth)
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun vaultFile(suffix: String): Path =
        Files.walk(vault).use { files -> files.filter { it.name.endsWith(suffix) }.findFirst().get() }

    @Test
    fun `an installation syncs only with its own signature, once per challenge`() =
        testApplication {
            val phone = installation()
            assertEquals(HttpStatusCode.NotFound, phone.owner.post("$base/${phone.id}/challenge").status)
            phone.save("\"10-19\"", "open", true)
            for (path in listOf("manifest", "files/x")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get("$base/${phone.id}/$path").status)
                assertEquals(HttpStatusCode.PreconditionFailed, phone.fetch(path).status)
            }
            assertEquals(HttpStatusCode.PreconditionFailed, phone.ack("x").status)
            val first = phone.challenge()
            val other =
                KeyPairGenerator
                    .getInstance("EC")
                    .apply { initialize(ECGenParameterSpec("secp256r1")) }
                    .generateKeyPair()
            val text = "chiro device sync v1 ${phone.binding} ${phone.id} $first"
            assertEquals(HttpStatusCode.Forbidden, phone.answer(first, phone.sign(text, other)).status)
            // A wrong answer uses the challenge up, and the words for a change of the registration are no proof.
            assertEquals(HttpStatusCode.PreconditionFailed, phone.answer(first).status)
            val second = phone.challenge()
            assertEquals(HttpStatusCode.Forbidden, phone.answer(second, phone.sign("chiro device v1 $second")).status)
            phone.prove()
            val answer = phone.fetch("manifest")
            assertEquals(HttpStatusCode.OK, answer.status)
            assertEquals("no-store", answer.headers["Cache-Control"])
            // The proof belongs to the session that got it.
            val elsewhere = signedIn(vault, data)
            val foreign =
                elsewhere.client.get("$base/${phone.id}/manifest") { header("X-Chiro-Device-Proof", phone.proof) }
            assertEquals(HttpStatusCode.PreconditionFailed, foreign.status)
        }

    @Test
    fun `the manifest names every selected file by its version, and an unchanged one is not sent again`() =
        testApplication {
            val phone = installation()
            phone.save("\"10-19\",\"30-39\"", "ask", true)
            phone.prove()
            val manifest = phone.manifest()
            val generation = manifest.str("generation")!!
            assertEquals(phone.binding, manifest.str("vault"))
            assertEquals(
                listOf("open", "redacted", "ask"),
                manifest["tiers"]!!.jsonArray.map { it.str("id") },
            )
            assertTrue(manifest.documents.size > 1)
            for (document in manifest.documents) {
                assertTrue(document.str("folder")!!.take(5) in setOf("10-19", "30-39"))
                assertNotEquals("sealed", document.str("tier"))
                assertFalse("path" in document.obj || "flags" in document.obj)
                val response = phone.file(document)
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("no-store", response.headers["Cache-Control"])
                val bytes = response.bodyAsBytes()
                assertEquals(document.str("sha256"), sha256(bytes))
                assertEquals(document.str("size"), bytes.size.toString())
            }
            val again = OwnerBrowser.parsed(phone.fetch("manifest?generation=$generation")).obj
            assertEquals(setOf("generation", "unchanged"), again.keys)
            assertEquals(HttpStatusCode.Conflict, phone.ack("0".repeat(64)).status)
            repeat(2) { assertEquals(HttpStatusCode.OK, phone.ack(generation).status) }
            val listed =
                phone.owner
                    .json(base)
                    .obj["devices"]!!
                    .jsonArray
                    .single()
                    .obj
            assertEquals(generation, listed["synced"]!!.str("generation"))
            assertEquals(manifest.documents.size.toString(), listed["synced"]!!.str("files"))
            // Another selection starts over: what was reported was the earlier one.
            phone.save("\"10-19\"", "ask", true)
            assertEquals(HttpStatusCode.PreconditionFailed, phone.fetch("manifest").status)
            val changed =
                phone.owner
                    .json(base)
                    .obj["devices"]!!
                    .jsonArray
                    .single()
                    .obj
            assertTrue(changed["synced"] in setOf(null, JsonNull))
        }

    @Test
    fun `a device says whether its browser keeps the documents, and when it deleted them`() =
        testApplication {
            val phone = installation()
            assertEquals(HttpStatusCode.NotFound, phone.owner.post("$base/${phone.id}/lost", "{}").status)
            phone.save("\"10-19\"", "open", true)
            phone.prove()

            suspend fun listed() =
                phone.owner
                    .json(base)
                    .obj["devices"]!!
                    .jsonArray
                    .single()
                    .obj
            val generation = phone.manifest().str("generation")!!
            // An app from before this says nothing about it.
            assertEquals(HttpStatusCode.OK, phone.ack(generation).status)
            assertTrue(listed()["kept"] in setOf(null, JsonNull))
            assertEquals(HttpStatusCode.OK, phone.ack(generation, kept = false).status)
            assertEquals("false", listed().str("kept"))
            assertEquals(HttpStatusCode.OK, phone.owner.post("$base/${phone.id}/lost", "{}").status)
            val lost = listed().str("lost")
            assertTrue(lost != null)
            // It says so at every start: the first time stands, and the last sync stays on record.
            assertEquals(HttpStatusCode.OK, phone.owner.post("$base/${phone.id}/lost", "{}").status)
            assertEquals(lost, listed().str("lost"))
            assertEquals(generation, listed()["synced"]!!.str("generation"))
            assertEquals(HttpStatusCode.OK, phone.ack(generation, kept = true).status)
            assertTrue(listed()["lost"] in setOf(null, JsonNull))
            assertEquals("true", listed().str("kept"))
            val retire = "{\"version\":${phone.version}}"
            assertEquals(HttpStatusCode.OK, phone.owner.post("$base/${phone.id}/retire", retire).status)
            assertEquals(HttpStatusCode.Gone, phone.owner.post("$base/${phone.id}/lost", "{}").status)
        }

    @Test
    fun `a catalog carries no notes, no file versions and no files`() =
        testApplication {
            val marker = "Beispielnotiz Leuchtturm"
            val notes = vaultFile("Jahreslizenz Code-Editor.pdf.md")
            val read = "Beispieltext Uhrwerk"
            notes.writeText(
                notes.readText().substringBefore("## Notes") + "## Notes\n$marker\n\n## Extracted text\n$read\n",
            )
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            val full = phone.manifest()
            assertTrue(marker in full.toString())
            assertFalse(read in full.toString())
            phone.save("\"30-39\"", "ask", false)
            phone.prove()
            val catalog = phone.manifest()
            assertEquals(full.documents.map { it.str("id") }, catalog.documents.map { it.str("id") })
            assertFalse(marker in catalog.toString())
            assertTrue(catalog.documents.none { it.str("sha256") != null })
            assertEquals(HttpStatusCode.Conflict, phone.file(full.documents.first()).status)
        }

    @Test
    fun `a file is checked again when it is fetched`() =
        testApplication {
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            val manifest = phone.manifest()
            val document = manifest.documents.first { it.str("fileName")!!.endsWith("Code-Editor.pdf") }
            assertEquals(HttpStatusCode.Conflict, phone.fetch("files/${document.str("id")}").status)
            assertEquals(HttpStatusCode.Conflict, phone.fetch("files/unknown?sha256=${document.str("sha256")}").status)
            // The folder becomes stricter between the manifest and the file.
            val note = vault.resolve(document.str("folder")!!).let { it.resolve("${it.name}.md") }
            val before = note.readText()
            note.writeText(before.replaceFirst("---\n", "---\ntier: sealed\n"))
            assertEquals(HttpStatusCode.Conflict, phone.file(document).status)
            assertTrue(phone.manifest().documents.none { it.str("id") == document.str("id") })
            note.writeText(before)
            assertEquals(HttpStatusCode.OK, phone.file(document).status)
            // Policies chiro cannot read are a refusal, never an empty selection.
            val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
            policies.writeText("broken: [")
            assertEquals(HttpStatusCode.Conflict, phone.fetch("manifest").status)
            assertEquals(HttpStatusCode.Conflict, phone.file(document).status)
        }

    @Test
    fun `a stricter folder or document counts before the watcher reports it`() =
        testApplication {
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            // From here on the service trusts its last scan, and nobody tells it of a change.
            service.watching(true)
            val document = phone.manifest().documents.first { it.str("fileName")!!.endsWith("Code-Editor.pdf") }
            assertEquals(HttpStatusCode.OK, phone.file(document).status)
            val folder = vault.resolve(document.str("folder")!!)
            for (note in listOf(
                folder.resolve("${folder.name}.md"),
                folder.resolve("${document.str("fileName")}.md"),
            )) {
                val before = note.readText()
                val sealed = before.lines().filterNot { it.startsWith("tier:") }.joinToString("\n")
                note.writeText(sealed.replaceFirst("---\n", "---\ntier: sealed\n"))
                assertEquals(HttpStatusCode.Conflict, phone.file(document).status, note.name)
                assertTrue(phone.manifest().documents.none { it.str("id") == document.str("id") }, note.name)
                note.writeText(before)
                assertEquals(HttpStatusCode.OK, phone.file(document).status, note.name)
            }
        }

    @Test
    fun `a tier no longer allowed offline leaves the device, and comes back only once it is confirmed`() =
        testApplication {
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
            val before = policies.readText()

            suspend fun held() =
                phone
                    .manifest()
                    .documents
                    .map { it.str("tier") }
                    .toSet()
            val all = phone.manifest().documents
            val ask = all.first { it.str("tier") == "ask" }
            assertTrue(held().size > 1)
            policies.writeText(
                before.replace("    cloud: approve_redacted\n", "    cloud: approve_redacted\n    offline: none\n"),
            )
            assertFalse("ask" in held())
            assertEquals(HttpStatusCode.Conflict, phone.file(ask).status)
            // Allowed again, it waits for the owner's confirmation on the device.
            policies.writeText(before)
            assertFalse("ask" in held())
            // A tier in the middle can be left out.
            policies.writeText(before.replace("    cloud: redacted\n", "    cloud: redacted\n    offline: none\n"))
            assertFalse("redacted" in held())
            phone.save("\"30-39\"", "ask", true, listOf("open", "ask"))
            phone.prove()
            assertTrue("ask" in held())
            // Allowed again: still nothing of it until the owner confirms on the device.
            policies.writeText(before)
            assertFalse("redacted" in held())
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            assertEquals(all.size, phone.manifest().documents.size)
        }

    @Test
    fun `the last tier syncs once it is allowed, and an encrypted document as its age file with the wrapped key`() =
        testApplication {
            // What chiro leaves behind when it encrypts a document; the file only has to be opaque here.
            val file = vaultFile("Jahreslizenz Code-Editor.pdf")
            val cipher = "age-encryption.org/v1 opaque".toByteArray()
            val notes = file.resolveSibling("${file.name}.md")
            val plain = sha256(file.readBytes())
            val sealing = "tier: sealed\nencrypted: age\nplain_sha256: $plain"
            val own =
                notes
                    .readText()
                    .replace("file: \"${file.name}\"", "file: \"${file.name}.age\"")
                    .replace("sha256: $plain", "sha256: ${sha256(cipher)}")
                    .replaceFirst("---\n", "---\n$sealing\n")
            val age = file.resolveSibling("${file.name}.age")
            age.writeBytes(cipher)
            age.resolveSibling("${age.name}.md").writeText(own)
            Files.delete(file)
            Files.delete(notes)
            val wrap = PasskeyWrap("Y3JlZA", "Phone", "localhost", "2026-01-02", "A".repeat(16), "d3JhcA")
            val encryption = Encryption("age1" + "q".repeat(58), "2026-01-02", "A".repeat(43), listOf(wrap))
            vault.resolve("00-09 System/01 Chiro/encryption.yaml").writeText(encryption.yaml())
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            val closed = phone.manifest()
            assertTrue(closed.documents.none { it.str("fileName") == file.name })
            assertTrue(closed["key"] in setOf(null, JsonNull))

            val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
            val sealed = policies.readText().substringAfter("id: sealed").substringBefore("\nrules:")
            policies.writeText(policies.readText().replace(sealed, sealed.trimEnd() + "\n    offline: allow\n"))
            assertEquals(closed.documents.size, phone.manifest().documents.size, "it waits for the owner")
            phone.save("\"30-39\"", "sealed", true, listOf("open", "redacted", "ask", "sealed"))
            phone.prove()
            val manifest = phone.manifest()
            val document = manifest.documents.single { it.str("fileName") == file.name }
            assertEquals("sealed", document.str("tier"))
            assertEquals("pdf", document.str("media"))
            assertEquals("true", document.str("encrypted"))
            assertEquals(1, manifest.documents.count { it.str("encrypted") == "true" })
            assertContentEquals(cipher, phone.file(document).bodyAsBytes())
            val key = manifest["key"]!!
            assertEquals(encryption.recipient, key.str("recipient"))
            assertEquals(encryption.prfSalt, key.str("prfSalt"))
            val sent = key.obj["wraps"]!!.jsonArray.single()
            assertEquals(wrap.wrapped, sent.str("wrapped"))
            assertEquals(setOf("credential", "rp", "nonce", "wrapped"), sent.obj.keys)
            // Titles and details alone need no key.
            phone.save("\"30-39\"", "sealed", false, listOf("open", "redacted", "ask", "sealed"))
            phone.prove()
            assertTrue(phone.manifest()["key"] in setOf(null, JsonNull))
        }

    @Test
    fun `retirement ends a sync between the manifest and a file`() =
        testApplication {
            val phone = installation()
            phone.save("\"30-39\"", "ask", true)
            phone.prove()
            val manifest = phone.manifest()
            phone.owner.postJson("$base/${phone.id}/retire", """{"version":${phone.version}}""")
            assertEquals(HttpStatusCode.Gone, phone.file(manifest.documents.first()).status)
            assertEquals(HttpStatusCode.Gone, phone.fetch("manifest").status)
            assertEquals(HttpStatusCode.Gone, phone.ack(manifest.str("generation")!!).status)
            assertEquals(HttpStatusCode.Gone, phone.owner.post("$base/${phone.id}/challenge").status)
        }
}
