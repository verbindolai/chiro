package chiro.core.intake

import chiro.core.ai.ModelCallFailed
import chiro.core.classify.ClassifierClient
import chiro.core.classify.ClassifierModel
import chiro.core.classify.CloudClassifier
import chiro.core.classify.ModelReply
import chiro.core.service.VaultService
import chiro.core.vault.Document
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReviewWorkerTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-reviews")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val sent = mutableListOf<String>()

    /** What the model does with a call, before it files every document in 12.01. */
    private var onCall: () -> Unit = {}
    private var now: Instant = Instant.parse("2026-02-03T10:00:00Z")
    private val clock =
        object : Clock() {
            override fun instant() = now

            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId) = this
        }
    private var classifier: CloudClassifier? =
        CloudClassifier(
            ClassifierClient(CLASSIFIER, "Cloud classifier", active = true),
            ClassifierModel { _, user, _ ->
                sent += user
                onCall()
                ModelReply.of(
                    buildJsonObject {
                        put(
                            "answers",
                            buildJsonArray {
                                for (n in 1..user.lines().count { "Notiz-" in it }) {
                                    add(
                                        buildJsonObject {
                                            put("n", n)
                                            put("id", "12.01")
                                        },
                                    )
                                }
                            },
                        )
                    },
                )
            },
            service.audit(),
        )

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /** A worker whose passes only the test runs. */
    private fun worker(retries: List<Duration> = ReviewWorker.RETRIES) =
        ReviewWorker(service, { classifier }, retries = retries, gather = Duration.ofHours(1), clock = clock)

    private fun capture(
        worker: ReviewWorker,
        n: Int,
    ): String {
        val capture = Capture(service, temp.resolve("staging"), later = worker)
        return capture
            .staged { staging ->
                Files.writeString(staging.resolve("Notiz-$n.txt"), "Ein kurzer Satz, Nummer $n.")
                capture.take(staging, "Notiz-$n.txt")
            }.id!!
    }

    private fun document(id: String): Document = assertNotNull(service.snapshot!!.document(id))

    private fun by(id: String) = document(id).meta.suggestion["by"]

    @Test
    fun `an upload waits for no classifier, and several go out in one call`() {
        worker().use { worker ->
            val ids = (1..3).map { capture(worker, it) }
            assertEquals(emptyList(), sent)
            assertEquals(ids.toSet(), worker.pending)

            worker.pass()
            assertEquals(1, sent.size)
            (1..3).forEach { assertContains(sent.single(), "Notiz-$it") }
            ids.forEach { assertEquals("client:$CLASSIFIER", by(it)) }
            assertEquals(emptySet(), worker.pending)
            assertEquals(emptyList(), service.pendingPlans())
            worker.pass()
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun `what waits is still there after a restart`() {
        val id = worker().use { capture(it, 1) }
        worker().use { worker ->
            assertEquals(setOf(id), worker.pending)
            worker.pass()
            assertEquals("client:$CLASSIFIER", by(id))
        }
        worker().use { assertEquals(emptySet(), it.pending) }
    }

    @Test
    fun `a call that does not get through is made again later, until the retries are used up`() {
        onCall = { throw ModelCallFailed("network error (ConnectException)") }
        worker(listOf(Duration.ofMinutes(1), Duration.ofMinutes(5))).use { worker ->
            val first = capture(worker, 1)
            worker.pass()
            assertEquals(1, sent.size)
            // The rules' suggestion counts meanwhile.
            assertEquals(emptySet(), worker.pending)
            worker.pass()
            assertEquals(1, sent.size)
            now += Duration.ofMinutes(1)
            onCall = {}
            worker.pass()
            assertEquals("client:$CLASSIFIER", by(first))

            onCall = { throw ModelCallFailed("HTTP 529", 529) }
            sent.clear()
            val second = capture(worker, 2)
            repeat(5) {
                worker.pass()
                now += Duration.ofMinutes(10)
            }
            assertEquals(3, sent.size)
            assertNull(by(second))
        }
    }

    @Test
    fun `a call the provider refuses is not made again`() {
        onCall = { throw ModelCallFailed("HTTP 401", 401) }
        worker().use { worker ->
            capture(worker, 1)
            worker.pass()
            now += Duration.ofDays(1)
            worker.pass()
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun `a document filed while the classifier reads it keeps no suggestion, the others get theirs`() {
        worker().use { worker ->
            val (filed, stays) = (1..2).map { capture(worker, it) }
            onCall = {
                val folder = "10-19 Finanzen/12 Rechnungen & Belege/12.01 Voltwerk Elektronik"
                service.apply(Inbox(service).file(filed, Filing(folder, "Notiz", LocalDate.parse("2026-02-03"))).id)
            }
            worker.pass()
            assertEquals(emptyMap(), document(filed).meta.suggestion)
            assertNull(document(filed).meta.status)
            assertEquals("client:$CLASSIFIER", by(stays))
        }
    }

    @Test
    fun `with the classifier off nothing waits, and what waited is let go`() {
        worker().use { worker ->
            capture(worker, 1)
            classifier = null
            assertFalse(worker.active)
            worker.pass()
            assertEquals(emptySet(), worker.pending)
            capture(worker, 2)
            assertEquals(emptySet(), worker.pending)
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun `accepting all leaves out what still waits`() {
        worker().use { worker ->
            val id = capture(worker, 1)
            worker.pass()
            val all = assertNotNull(Inbox(service).acceptAll())
            assertTrue(all.ops.any { it.toString().contains(id) })
            service.reject(all.id)
            val without = Inbox(service).acceptAll(waiting = setOf(id))
            assertFalse(without?.ops.orEmpty().any { it.toString().contains(id) })
        }
    }

    @Test
    fun `a suggestion reads back from the notes as it was written`() {
        val s =
            FilingSuggestion(
                folder = "10-19 Finanzen/12 Rechnungen & Belege/12.09 Neu",
                newFolder = true,
                title = "Rechnung",
                date = LocalDate.parse("2026-02-03"),
                correspondent = "Voltwerk",
                type = "invoice",
                tags = listOf("a", "b"),
                confidence = 0.0,
                by = "client:$CLASSIFIER",
                classifier = SuggestedFields(type = "invoice", tags = listOf("b")),
                rules = SuggestedFields(type = "contract"),
            )
        val id = worker().use { capture(it, 1) }
        val plan = service.propose(listOf(chiro.core.plan.SetMetadata(id, set = Inbox.toMetadata(s))), by = "chiro")
        service.apply(plan.id)
        assertEquals(s, Inbox.suggestion(document(id).meta))
    }

    private companion object {
        const val CLASSIFIER = "01M9GHX1E0VWM8DPPA46AAT04D"
    }
}
