package chiro.core.pii

import chiro.core.encryption.Encryption
import chiro.core.gateway.DocumentText
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.plan.Encrypt
import chiro.core.plan.SetMetadata
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.redaction.Placeholders
import chiro.core.service.VaultService
import chiro.core.vault.Document
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Documents with the same text share its analysis. Encrypting one of them must not take the
 * analysis from the others, and must not leave one that only encrypted documents had.
 */
class SharedAnalysesTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-shared").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }
    private val store = PiiStore.of(vault)
    private val detector =
        object : PiiDetector {
            val asked = mutableListOf<String>()

            override fun version() = "v1"

            override fun analyze(text: String): Analysis {
                asked += text
                return Analysis("v1", emptyList())
            }
        }
    private val worker = PiiWorker(service, detector, store)

    @AfterTest
    fun cleanUp() {
        worker.close()
        vault.parent.toFile().deleteRecursively()
    }

    private fun texts(d: Document) = DocumentText(vault).segments(d).filter { it.isNotBlank() }

    private fun analysed(text: String) = store.get(text, "v1") != null

    private fun doc(id: String) = service.snapshot!!.documents.single { it.meta.id == id }

    /** The PDFs that are analysed, each given [SHARED] as its notes. */
    private fun withSharedNotes(count: Int): List<Document> {
        val snapshot = service.snapshot!!
        val policies = Policies.of(snapshot)!!
        val chosen =
            PiiWorker
                .needsDetection(snapshot.documents, policies, TierResolver(policies, snapshot.folderNotes))
                .filter { it.path.endsWith(".pdf") && it.meta.sha256 != null && texts(it).size > 1 }
                .distinctBy { texts(it).first() }
                .take(count)
        assertEquals(count, chosen.size)
        chosen.forEach { notes(it, SHARED) }
        service.sync()
        return chosen.map { doc(it.meta.id!!) }
    }

    /** Replaces the body of [d]'s notes file with [body]. */
    private fun notes(
        d: Document,
        body: String,
    ) {
        val file = vault.resolve(d.notesPath!!)
        val head =
            file
                .readText()
                .split("---\n")
                .take(2)
                .joinToString("---\n")
        file.writeText("$head---\n![[${d.fileName}]]\n\n$body\n")
    }

    private fun encrypt(vararg documents: Document) {
        if (!vault.resolve(Encryption.FILE).exists()) {
            service.changeSystemFile(Encryption.FILE) { _, _ ->
                Encryption(
                    Age.recipientOf(Age.generateIdentity()),
                    "2031-04-05T06:07:08Z",
                    "A".repeat(43),
                    emptyList(),
                ).yaml() to listOf(JournalEvent(type = JournalEvent.ENCRYPTION_CHANGED, by = "user", change = "on"))
            }
            service.sync()
        }
        val ops = documents.map { SetMetadata(it.meta.id!!, mapOf("tier" to JsonPrimitive("sealed"))) }
        val plan = service.propose(ops, "user")
        assertEquals(documents.size, plan.ops.count { it is Encrypt })
        service.applyPlan(plan.id)
        service.sync()
        assertTrue(documents.all { doc(it.meta.id!!).encrypted })
    }

    @Test
    fun `encrypting a document leaves the analysis another one needs, and takes its own`() {
        val (a, b) = withSharedNotes(2)
        worker.pass()
        val own = texts(a).filter { it != SHARED && it !in texts(b) }
        assertTrue(own.isNotEmpty() && own.all(::analysed) && analysed(SHARED))

        encrypt(a)
        assertTrue(analysed(SHARED), "the other document still has this text")
        assertTrue(own.none(::analysed), "what only the encrypted document had is gone")
        val redaction = GatewayRedaction(KnownSecretsSource(null), store, { "v1" })
        val placeholders = Placeholders()
        DocumentText(vault).read(doc(b.meta.id!!)) { redaction.text(it, placeholders) }
    }

    @Test
    fun `the last document with a text takes its analysis along, also when several are encrypted at once`() {
        val (a, b, c) = withSharedNotes(3)
        worker.pass()
        encrypt(a)
        assertTrue(analysed(SHARED))
        encrypt(b, c)
        assertFalse(analysed(SHARED), "only encrypted documents had it")
    }

    @Test
    fun `an analysis no document needs any more goes with the next pass`() {
        val (a, b) = withSharedNotes(2)
        worker.pass()
        encrypt(a)
        assertTrue(analysed(SHARED))
        notes(b, "## Notes\nSomething else.")
        service.sync()
        worker.pass()
        assertFalse(analysed(SHARED))
        assertTrue(texts(doc(b.meta.id!!)).all(::analysed))
    }

    @Test
    fun `a document whose tier needs no analysis for now keeps the one it has`() {
        val (a) = withSharedNotes(1)
        worker.pass()
        val before = texts(a)
        service.applyPlan(
            service.propose(listOf(SetMetadata(a.meta.id!!, mapOf("tier" to JsonPrimitive("open")))), "user").id,
        )
        service.sync()
        worker.pass()
        assertTrue(before.all(::analysed))
    }

    @Test
    fun `a missing analysis is made again, also for documents checked by an earlier version`() {
        val documents = withSharedNotes(2)
        worker.pass()
        val file = vault.resolve(".chiro/pii/${PiiStore.sha256(SHARED)}.json")
        file.deleteExisting()
        detector.asked.clear()
        worker.pass()
        assertEquals(listOf(SHARED), detector.asked)

        // Earlier versions kept the key alone, and never looked whether the analyses were there.
        val entries = vault.resolve(".chiro/pii/checked").listDirectoryEntries()
        assertTrue(entries.size >= documents.size)
        entries.forEach { it.writeText(it.readLines().first()) }
        file.deleteExisting()
        detector.asked.clear()
        worker.pass()
        assertEquals(listOf(SHARED), detector.asked)
    }

    private companion object {
        const val SHARED = "## Notes\nThe same line in several documents."
    }
}
