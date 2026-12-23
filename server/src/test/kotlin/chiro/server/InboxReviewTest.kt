package chiro.server

import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The classifier's review in the background, end to end: an upload is answered while the model still thinks. */
class InboxReviewTest {
    private val root = createTempDirectory("chiro-inbox-review")
    private val vault = root.resolve("vault")

    /** Holds the model's answer back until the test has looked. */
    private val answer = CountDownLatch(1)
    private val model =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/v1/chat/completions") { exchange ->
                val files =
                    Regex(
                        """\\n\d+\. """,
                    ).findAll("\\n" + exchange.requestBody.readBytes().decodeToString()).count()
                answer.await(30, TimeUnit.SECONDS)
                val answers = (1..files.coerceAtLeast(1)).joinToString { """{\"n\":$it,\"id\":\"12.01\"}""" }
                val body =
                    (
                        """{"choices":[{"finish_reason":"stop","message":{"content":"{\"answers\":[$answers]}"}}],""" +
                            """"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
                    ).toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

    @AfterTest
    fun cleanUp() {
        answer.countDown()
        model.stop(0)
        root.toFile().deleteRecursively()
    }

    @Test
    fun `an upload is answered before the classifier, which is waited for in the inbox and by accept all`() =
        testApplication {
            Path
                .of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
                .toFile()
                .copyRecursively(vault.toFile())
            val clients = vault.resolve("00-09 System/01 Chiro/clients.yaml")
            val off = "    model: claude-haiku-5-5\n    active: false"
            assertContains(clients.readText(), off)
            clients.writeText(
                clients.readText().replace(off, "    provider: fake\n    model: stand-in\n    active: true"),
            )
            val settings = root.resolve("settings.json")
            settings.writeText(
                """{"ai":{"providers":[{"id":"fake","name":"Stand-in","type":"openai","trust":"local",""" +
                    """"baseUrl":"http://127.0.0.1:${model.address.port}/v1"}]}}""",
            )
            val service = VaultService(vault).also { it.sync() }
            application {
                chiroModule(
                    service,
                    backupSettings = settings,
                    ocrTools = null,
                    piiDetector = null,
                    secrets = KnownSecretsSource.NONE,
                    importsRoot = root.resolve("imports"),
                    onSetupLink = {},
                    importFolder = null,
                    environment = Environment.of(emptyMap()),
                )
            }
            startApplication()
            val owner = signedIn(vault)

            suspend fun listed(id: String): JsonObject =
                owner
                    .json("/api/inbox")
                    .obj["documents"]!!
                    .jsonArray
                    .single { it.obj["doc"]!!.str("id") == id }
                    .obj

            val response =
                owner.client.post("/api/inbox/upload?name=Notiz-1.txt") {
                    header("X-Chiro-CSRF", owner.csrf)
                    contentType(ContentType.Application.OctetStream)
                    setBody("Ein kurzer Satz, Nummer 1.".toByteArray())
                }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val taken = Json.parseToJsonElement(response.bodyAsText())
            assertEquals("true", taken.str("pending"))
            assertEquals(null, taken.str("folder"))
            val id = taken.str("id")!!
            assertEquals("suggestion", listed(id).str("waiting"))
            assertEquals("true", owner.json("/api/inbox").str("working"))
            val all = owner.postJson("/api/inbox/accept-all").toString()
            assertFalse(id in all, all)

            answer.countDown()
            val deadline = System.nanoTime() + 20_000_000_000
            while (listed(id).str("waiting") != null && System.nanoTime() < deadline) delay(50)
            assertEquals(null, listed(id).str("waiting"))
            assertContains(listed(id)["suggestion"].toString(), "12.01")
        }
}
