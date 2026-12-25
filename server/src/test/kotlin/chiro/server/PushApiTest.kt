package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pushes to the web app: who may turn them on, what the page shows of them, and how they end. */
class PushApiTest {
    private val root = createTempDirectory("chiro-push-api")
    private val vault: Path = root.resolve("vault")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.start() {
        application {
            chiroModule(
                VaultService(vault).also { it.sync() },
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

    /** Any point on the curve does for the browser's key: the one chiro just made. */
    private fun subscription(
        key: String,
        confirm: JsonObject?,
        endpoint: String = "https://fcm.googleapis.com/fcm/send/example",
    ) = buildJsonObject {
        put("endpoint", endpoint)
        put("p256dh", key)
        put("auth", "AAECAwQFBgcICQoLDA0ODw")
        confirm?.let { put("confirm", it) }
    }.toString()

    @Test
    fun `pushes are turned on with the touch of a passkey, listed without their address, and turned off`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator("http://localhost")
            val owner = signedInWith(laptop, vault)
            val key = owner.json("/api/push").str("publicKey")!!
            assertEquals("off", pushes(owner))

            // A stolen session alone, or a touch for something else, turns none on.
            assertEquals(HttpStatusCode.PreconditionRequired, owner.post("/api/push", subscription(key, null)).status)
            val other = owner.touch(laptop, "link")
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/push", subscription(key, other)).status)
            // Nor does chiro send to an address of the browser's choice.
            val inside = subscription(key, owner.touch(laptop, "pushes"), "https://192.0.2.1/router")
            assertEquals(HttpStatusCode.BadRequest, owner.post("/api/push", inside).status)

            val id = owner.postJson("/api/push", subscription(key, owner.touch(laptop, "pushes"))).str("id")!!
            val listed = owner.get("/api/push").bodyAsText()
            assertTrue(id in listed)
            assertFalse("fcm" in listed || "AAECAwQF" in listed, listed)
            assertEquals("on", pushes(owner))

            assertEquals(HttpStatusCode.OK, owner.delete("/api/push/$id").status)
            assertEquals(HttpStatusCode.NotFound, owner.delete("/api/push/$id").status)
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/push/$id/test").status)
            assertEquals("off", pushes(owner))
        }

    private suspend fun pushes(owner: OwnerBrowser): String? =
        owner
            .json("/api/setup/services")
            .jsonArray
            .first { it.str("id") == "pushes" }
            .str("state")
}
