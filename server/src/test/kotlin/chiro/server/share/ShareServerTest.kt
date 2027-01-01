package chiro.server.share

import chiro.core.share.ShareFolder
import chiro.core.share.SharedFile
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ShareServerTest {
    private val dir = Files.createTempDirectory("share")
    private val folder = ShareFolder(dir)

    private fun link() =
        folder.add(
            SharedFile.Manifest("Invoice from the plumber", "invoice.pdf", "application/pdf"),
            "content".byteInputStream(),
            Duration.ofHours(1),
        )

    private fun test(block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application { shareModule(folder) }
            block()
        }

    @Test
    fun `a link gives the page and the encrypted file, and nothing readable`() =
        test {
            val link = link()
            val page = client.get("/s/${link.id}")
            assertEquals(HttpStatusCode.OK, page.status)
            assertFalse("plumber" in page.bodyAsText())
            val file = client.get("/s/${link.id}/file")
            assertContentEquals(dir.resolve(link.id).readBytes(), file.bodyAsBytes())
            assertEquals("application/octet-stream", file.headers["Content-Type"])
        }

    @Test
    fun `an ended link, a wrong one and any other address look the same`() =
        test {
            val link = link()
            folder.end(link.id)
            dir.resolve("notes.txt").writeText("not shared")
            val answers =
                listOf(
                    "/s/${link.id}",
                    "/s/${link.id}/file",
                    "/s/AAAAAAAAAAAAAAAAAAAAAA",
                    "/s/notes.txt/file",
                    "/s/..%2Fnotes.txt/file",
                    "/",
                    "/s/",
                    "/api/status",
                    "/gone.html",
                ).map { client.get(it) }
            for (answer in answers) assertEquals(HttpStatusCode.NotFound, answer.status)
            assertEquals(1, answers.map { it.bodyAsText() }.toSet().size)
            assertContains(answers.first().bodyAsText(), "no longer available")
        }

    @Test
    fun `every answer keeps itself out of caches, search engines and other pages`() =
        test {
            val link = link()
            val answers: List<HttpResponse> =
                listOf(
                    "/s/${link.id}",
                    "/s/${link.id}/file",
                    "/page.js",
                    "/open.js",
                    "/page.css",
                    "/icon.svg",
                    "/nothing",
                ).map { client.get(it) }
            for (answer in answers) {
                assertEquals("no-store", answer.headers["Cache-Control"])
                assertContains(answer.headers["X-Robots-Tag"].orEmpty(), "noindex")
                assertEquals("no-referrer", answer.headers["Referrer-Policy"])
                assertEquals("nosniff", answer.headers["X-Content-Type-Options"])
                assertContains(answer.headers["Content-Security-Policy"].orEmpty(), "default-src 'none'")
            }
        }

    @Test
    fun `nothing can be sent to it`() =
        test {
            val link = link()
            assertFalse(
                client.post("/s/${link.id}").status.value < 400,
            )
        }
}
