package chiro.server

import chiro.core.journal.FilingRecord
import chiro.core.journal.SourceResult
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How good the suggestions were, in the web app. */
class FilingResultsApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-results-api")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun record(n: Int) =
        FilingRecord(
            doc = "01K0000000000000000000000$n",
            folder = "41.01",
            existed = true,
            source = "upload",
            text = true,
            builtin =
                SourceResult(
                    folder = "12.01",
                    similarity = 0.42,
                    logic = "neighbour",
                    folderRight = false,
                    categoryRight = false,
                ),
            classifier =
                SourceResult(
                    folder = "41.01",
                    model = "a-model",
                    folderRight = true,
                    categoryRight = true,
                ),
        ).let { if (n > 2) it.copy(classifier = null) else it }

    @Test
    fun `the page's numbers, the saved totals, a test and the deletion`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            for (path in listOf("results", "results/numbers")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/filing/$path").status)
            }
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/filing/results").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/filing/results/test").status)
            val browser = signedIn(vault)
            assertEquals("false", browser.json("/api/filing/results").obj.str("recorded"))

            service.results()!!.append((1..4).map(::record))
            val page = browser.json("/api/filing/results?months=3").obj
            assertEquals(listOf("4", "2", "2", "0"), listOf("filed", "right", "changed", "none").map { page.str(it) })
            assertEquals(listOf("builtin", "classifier"), page["sources"]!!.jsonArray.map { it.obj.str("source") })
            val corrected = page["corrected"]!!.jsonArray.single().obj
            assertEquals("2", corrected.str("times"))
            assertTrue(corrected.str("to")!!.startsWith("40-49 Gesundheit/"))

            assertEquals(HttpStatusCode.OK, browser.post("/api/filing/results/test", "{}").status)
            repeat(200) {
                if (browser
                        .json("/api/filing/results")
                        .obj["tests"]!!
                        .jsonArray
                        .isEmpty()
                ) {
                    delay(50)
                }
            }
            val tested =
                browser
                    .json("/api/filing/results")
                    .obj["tests"]!!
                    .jsonArray
                    .single()
                    .obj
            assertTrue(tested.str("documents")!!.toInt() > 0)

            // Totals only: no folder, no document.
            val numbers = browser.json("/api/filing/results/numbers")
            assertEquals("4", numbers.obj.str("filed"))
            val by = numbers.obj["by"]!!.obj["builtin"]!!.obj
            assertEquals("4", by["logic"]!!.obj["neighbour"]!!.obj.str("of"))
            assertEquals(setOf("0.4"), by["similarity"]!!.jsonObject.keys)
            assertEquals(1, numbers.obj["archiveTests"]!!.jsonArray.size)
            for (word in listOf("01K0", "12.01", "41.01", "Gesundheit")) assertFalse(word in numbers.toString(), word)

            assertEquals(HttpStatusCode.NoContent, browser.delete("/api/filing/results").status)
            val after = browser.json("/api/filing/results").obj
            assertEquals("false", after.str("recorded"))
            assertEquals(0, after["tests"]!!.jsonArray.size)
        }
}
