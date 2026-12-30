package chiro.server

import chiro.core.filing.FilingRules
import chiro.core.intake.Suggester
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The owner's filing rules in the web app. */
class FilingApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-filing-api")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val file = vault.resolve("00-09 System/01 Chiro/filing.yaml")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun rule(
        name: String,
        word: String,
        folder: String,
    ) = """{"name":"$name","conditions":[{"where":"head","any":["$word"]}],"folder":"$folder"}"""

    @Test
    fun `rules are saved in order, journalled without their words, and previewed on filed documents`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/filing/rules").status)
            val browser = signedIn(vault)
            val folders = Suggester.folders(service.snapshot!!)
            val open = FilingRules.folderOf("12.01", folders)!!
            val sealed = FilingRules.folderOf("41.01", folders)!!

            val none = browser.json("/api/filing/rules").obj
            assertEquals("", none.str("version"))
            val body = """{"version":"","rules":[${rule(
                "Kasse",
                "Allbund",
                sealed,
            )},${rule("Belege", "Nordlicht", open)}]}"""
            assertEquals(HttpStatusCode.OK, browser.put("/api/filing/rules", body).status)
            val saved = browser.json("/api/filing/rules").obj
            val rules = saved["rules"]!!.jsonArray.map { it.obj }
            assertEquals(listOf("Kasse", "Belege"), rules.map { it.str("name") })
            assertEquals(listOf("true", "false"), rules.map { it.str("local") })
            assertTrue(rules.all { it.str("id") != null })
            val event = service.journal()!!.read().last()
            assertEquals(JournalEvent.FILING_CHANGED to "created", event.type to event.change)

            // An old page writes over nothing.
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/filing/rules", body).status)
            val gone = """{"version":"${saved.str(
                "version",
            )}","rules":[${rule("Weg", "x1", "10-19 Finanzen/12 Rechnungen & Belege/12.98 Weg")}]}"""
            assertEquals(HttpStatusCode.BadRequest, browser.put("/api/filing/rules", gone).status)

            val preview =
                browser
                    .postJson(
                        "/api/filing/rules/preview",
                        """{"rule":${rule("Kasse", "Allbund", sealed)}}""",
                    ).obj
            assertTrue(preview.str("inFolder")!!.toInt() > 0)
            assertEquals("true", preview.str("local"))

            file.writeText("rules: [")
            service.sync()
            val broken = browser.json("/api/filing/rules").obj
            assertTrue(broken.str("broken") != null)
            val over = """{"version":"${broken.str("version")}","rules":[]}"""
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/filing/rules", over).status)
            assertContains(file.readText(), "rules: [")
        }
}
