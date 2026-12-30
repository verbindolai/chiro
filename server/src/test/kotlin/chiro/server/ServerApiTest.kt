package chiro.server

import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Server page: where each setting comes from, which secrets are set, never their values. */
class ServerApiTest {
    private val root = createTempDirectory("chiro-server-page")
    private val vault = root.resolve("vault")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun `the server page names sources and secrets, never a secret's value`() =
        testApplication {
            Path
                .of(
                    System.getProperty("chiro.sampleVault") ?: "../sample-vault",
                ).toFile()
                .copyRecursively(vault.toFile())
            val tokenFile = root.resolve("rest-password").also { it.writeText("never-on-the-server-page\n") }
            val environment =
                Environment.of(
                    mapOf(
                        "CHIRO_COMPANIONS" to "ollama,pii",
                        "ANTHROPIC_API_KEY" to "sk-ant-never-on-the-page",
                        "RESTIC_REST_PASSWORD_FILE" to "$tokenFile",
                        "CHIRO_SECRETS_KEY" to "AGE-SECRET-KEY-NEVER-ON-THE-PAGE",
                        "CHIRO_SECRETS_KEY_FILE" to "$tokenFile",
                    ),
                )
            application {
                chiroModule(
                    VaultService(vault).also { it.sync() },
                    ocrTools = null,
                    piiDetector = null,
                    secrets = KnownSecretsSource.NONE,
                    importsRoot = root.resolve("imports"),
                    onSetupLink = {},
                    importFolder = null,
                    environment = environment,
                )
            }
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/server").status)

            val owner = signedIn(vault)
            val body = owner.get("/api/server").bodyAsText()
            for (value in listOf("sk-ant-never", "never-on-the-server", "AGE-SECRET-KEY-NEVER")) {
                assertFalse(value in body, "a secret's value on the page: $value")
            }
            val page = owner.json("/api/server").obj
            assertEquals(
                mapOf("ollama" to "\"http://ollama:11434\"", "pii" to "\"http://pii:3000\""),
                page["companions"]!!.jsonObject.mapValues { it.value.toString() },
            )
            val secrets = page["secrets"]!!.jsonArray.associate { it.str("name")!! to it.obj }
            assertEquals("ANTHROPIC_API_KEY", secrets["ANTHROPIC_API_KEY"]!!.str("source"))
            assertEquals("RESTIC_REST_PASSWORD_FILE", secrets["RESTIC_REST_PASSWORD"]!!.str("source"))
            assertEquals(null, secrets["CHIRO_SECRETS_KEY"]!!.str("source"))
            assertTrue(secrets["CHIRO_SECRETS_KEY"]!!.str("problem")!!.contains("both set"))
            assertEquals(1, page["problems"]!!.jsonArray.size)
            val services = page["services"]!!.jsonArray.associate { it.str("id")!! to it.obj }
            assertEquals("off", services["pii"]!!.str("state"), "no detector was given, whatever the environment says")
        }

    @Test
    fun `the names of the vault and the owner are kept, and only the owner reads them`() =
        testApplication {
            Path
                .of(
                    System.getProperty("chiro.sampleVault") ?: "../sample-vault",
                ).toFile()
                .copyRecursively(vault.toFile())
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
            assertEquals(HttpStatusCode.Unauthorized, client.put("/api/names") { setBody("{}") }.status)

            val owner = signedIn(vault)
            assertEquals(null, owner.json("/api/session").obj["names"]!!.str("vault"))

            val saved = OwnerBrowser.parsed(owner.put("/api/names", """{"vault":"  Test\n vault ","owner":" "}"""))
            assertEquals("Test vault", saved.str("vault"))
            assertEquals(null, saved.str("owner"))
            assertEquals("Test vault", owner.json("/api/session").obj["names"]!!.str("vault"))
            assertFalse("Test vault" in client.get("/api/session").bodyAsText(), "signed out, no name is told")

            // Each may be empty without the other, and both.
            val onlyOwner = OwnerBrowser.parsed(owner.put("/api/names", """{"vault":"","owner":"Alex"}"""))
            assertEquals(listOf(null, "Alex"), listOf(onlyOwner.str("vault"), onlyOwner.str("owner")))
            val neither = OwnerBrowser.parsed(owner.put("/api/names", """{"vault":"","owner":""}"""))
            assertEquals(listOf(null, null), listOf(neither.str("vault"), neither.str("owner")))
            owner.put("/api/names", """{"vault":"Test vault"}""")

            val long = owner.put("/api/names", """{"vault":"${"x".repeat(41)}"}""")
            assertEquals(HttpStatusCode.BadRequest, long.status)
            assertEquals("Test vault", owner.json("/api/session").obj["names"]!!.str("vault"))
        }
}
