package chiro.core.pii

import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Document
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The background workers skip a document whose file, notes body and model are as at its last
 * finished check, without reading it. A document a worker read again shows up as a question:
 * the injection check's answers are deleted between passes; PII detection, which makes a missing
 * analysis again, gets a file with other pages.
 */
class SkipUnchangedTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-skip").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    /** Deletes the cached model answers, but not the per-document keys. */
    private fun forgetAnswers(name: String) {
        val dir = vault.resolve(".chiro").resolve(name)
        dir.listDirectoryEntries("*.json").forEach { it.toFile().delete() }
    }

    private fun appendToNotes(d: Document) {
        val notes = vault.resolve(d.notesPath!!)
        notes.writeText(notes.readText() + "\nA line added to the notes.\n")
        service.sync()
    }

    private val filedPdf
        get() =
            service.snapshot!!.documents.first {
                it.kind == Document.Kind.FILE &&
                    it.meta.id != null &&
                    it.meta.sha256 != null &&
                    it.path.endsWith(".pdf") &&
                    it.location.zone == chiro.core.vault.Location.Zone.VAULT
            }

    private class Classifier {
        val asked = mutableListOf<String>()
        var version = "v1"
        var failAfter = Int.MAX_VALUE

        fun classify(t: String): InjectionVerdict {
            if (asked.size >= failAfter) throw PiiUnavailable("down for the test")
            asked += t
            return InjectionVerdict(version, 0.0, false)
        }
    }

    private fun injectionWorker(c: Classifier) = InjectionWorker(service, { c.version }, c::classify, pauseMillis = 0)

    @Test
    fun `injection - a second pass without changes reads nothing, a changed notes body or version re-reads`() {
        val c = Classifier()
        val worker = injectionWorker(c)
        worker.pass()
        assertTrue(c.asked.isNotEmpty())
        forgetAnswers("injection")
        c.asked.clear()
        worker.pass()
        assertEquals(emptyList(), c.asked)

        val d = filedPdf
        appendToNotes(d)
        worker.pass()
        // Only that document's pages and notes, nothing of any other.
        assertTrue(c.asked.isNotEmpty())
        assertTrue(c.asked.any { "A line added to the notes." in it })
        val one = c.asked.size
        c.asked.clear()
        worker.pass()
        assertEquals(emptyList(), c.asked)

        c.version = "v2"
        worker.pass()
        assertTrue(c.asked.size > one)
        worker.close()
    }

    @Test
    fun `injection - a changed file is read again`() {
        val c = Classifier()
        val worker = injectionWorker(c)
        worker.pass()
        forgetAnswers("injection")
        c.asked.clear()
        val d = filedPdf
        // New bytes in the file (a comment after its end), which sync records as a new sha256.
        vault.resolve(d.path).toFile().appendText("\n% changed\n")
        service.sync()
        val after = service.snapshot!!.documents.single { it.meta.id == d.meta.id }
        assertTrue(after.meta.sha256 != d.meta.sha256, "sync records the new sha256")
        worker.pass()
        assertTrue(c.asked.isNotEmpty())
        c.asked.clear()
        worker.pass()
        assertEquals(emptyList(), c.asked)
        worker.close()
    }

    @Test
    fun `injection - a pass cut short resumes where it stopped`() {
        val c = Classifier()
        c.failAfter = 3
        val worker = injectionWorker(c)
        worker.pass()
        assertTrue(worker.status.startsWith("waiting"))
        c.failAfter = Int.MAX_VALUE
        worker.pass()
        val total = c.asked.size
        // The texts asked before the cut are not asked again.
        assertEquals(c.asked.toSet().size, total)
        forgetAnswers("injection")
        c.asked.clear()
        worker.pass()
        assertEquals(emptyList(), c.asked)
        worker.close()
    }

    private class Detector : PiiDetector {
        var calls = 0
        var version = "v1"
        var failAfter = Int.MAX_VALUE

        override fun version() = version

        override fun analyze(text: String): Analysis {
            if (calls >= failAfter) throw PiiUnavailable("down for the test")
            calls++
            return Analysis(version, emptyList())
        }
    }

    /** A PDF that PII detection reads, and one with pages it has not analysed. */
    private fun analysedAndOtherPdf(): Pair<Document, Document> {
        val snapshot = service.snapshot!!
        val policies = Policies.of(snapshot)!!
        val text = chiro.core.gateway.DocumentText(vault)
        val store = PiiStore.of(vault)
        val pdfs = snapshot.documents.filter { it.path.endsWith(".pdf") && it.meta.sha256 != null }
        val needed =
            PiiWorker.needsDetection(snapshot.documents, policies, TierResolver(policies, snapshot.folderNotes))
        return pdfs.first { it in needed } to
            pdfs.first { d ->
                d !in needed && text.segments(d).first().let { it.isNotBlank() && store.any(it) == null }
            }
    }

    @Test
    fun `pii - unchanged documents are skipped, a changed notes body, tier or version is analysed again`() {
        val detector = Detector()
        val worker = PiiWorker(service, detector)
        worker.pass()
        assertTrue(detector.calls > 0)
        // Other pages in the file, which no sync has noticed: a pass that read it would ask about them.
        val (analysed, other) = analysedAndOtherPdf()
        val bytes = vault.resolve(analysed.path).readBytes()
        vault.resolve(analysed.path).writeBytes(vault.resolve(other.path).readBytes())
        detector.calls = 0
        worker.pass()
        assertEquals(0, detector.calls)
        vault.resolve(analysed.path).writeBytes(bytes)

        // An Open document made Ask by its own tier: now it needs an analysis.
        val snapshot = service.snapshot!!
        val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
        val open =
            snapshot.documents.first {
                it.kind == Document.Kind.FILE &&
                    it.meta.id != null &&
                    it.notesPath != null &&
                    it.location.zone == chiro.core.vault.Location.Zone.VAULT &&
                    resolver.resolve(it).effective == "open"
            }
        val notes = vault.resolve(open.notesPath!!)
        notes.writeText(notes.readText().replaceFirst("---\n", "---\ntier: ask\n"))
        service.sync()
        worker.pass()
        assertTrue(detector.calls > 0)
        detector.calls = 0
        worker.pass()
        assertEquals(0, detector.calls)

        val wanted =
            PiiWorker.needsDetection(
                service.snapshot!!.documents,
                Policies.of(service.snapshot!!)!!,
                TierResolver(Policies.of(service.snapshot!!)!!, service.snapshot!!.folderNotes),
            )
        appendToNotes(wanted.first { it.notesPath != null && it.kind == Document.Kind.FILE })
        worker.pass()
        assertTrue(detector.calls > 0)

        detector.calls = 0
        detector.version = "v2"
        worker.pass()
        assertTrue(detector.calls > 0)
        worker.close()
    }

    @Test
    fun `pii - a pass cut short resumes where it stopped`() {
        val detector = Detector()
        detector.failAfter = 3
        val worker = PiiWorker(service, detector, retryMinutes = 60)
        worker.pass()
        assertTrue(worker.status.startsWith("waiting"))
        detector.failAfter = Int.MAX_VALUE
        worker.pass()
        assertEquals("ready", worker.status)
        detector.calls = 0
        worker.pass()
        assertEquals(0, detector.calls)
        worker.close()
    }
}
