package chiro.core.ocr

import chiro.core.classify.ClassifierClient
import chiro.core.classify.ClassifierModel
import chiro.core.classify.CloudClassifier
import chiro.core.classify.ModelReply
import chiro.core.filing.Condition
import chiro.core.filing.FilingRule
import chiro.core.filing.FilingRules
import chiro.core.filing.Where
import chiro.core.intake.Capture
import chiro.core.intake.Importer
import chiro.core.intake.Inbox
import chiro.core.intake.ReviewWorker
import chiro.core.plan.Ocr
import chiro.core.plan.PlanRejected
import chiro.core.plan.SetMetadata
import chiro.core.service.VaultService
import chiro.core.text.PdfInspector
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultOcrTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-vault-ocr")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun byId(id: String): Document =
        VaultScanner(vault, verifyHashes = false).scan().documents.single {
            it.meta.id ==
                id
        }

    private fun key(key: String): Document = service.snapshot!!.documents.single { it.meta.raw["sample"] == key }

    private fun body(document: Document) = Frontmatter.parse(vault.resolve(document.notesPath!!).readText())!!.body

    /**
     * Stand-ins for OCRmyPDF and Tesseract, so the flow runs where the real ones are not
     * installed: the "OCR'd" PDF is a copy of the scan, the text is made up. [ocrmypdfExit] fails
     * before any text; [failAfterText] fails as OCRmyPDF does on a damaged JPEG, with the sidecar
     * written and a broken PDF left behind. With [text], both read that instead of their own.
     */
    private fun fakeTools(
        ocrmypdfExit: Int = 0,
        failAfterText: Int = 0,
        text: String? = null,
        languages: String = OcrTools.DEFAULT_LANGUAGES,
    ): OcrTools {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "the stand-ins are shell scripts")
        val bin = temp.resolve("bin").createDirectories()
        val said = bin.resolve("text.txt")
        text?.let { said.writeText(it) }
        val ocrmypdf =
            bin.resolve("ocrmypdf").also {
                it.writeText(
                    """
                    |#!/bin/sh
                    |[ "${'$'}1" = "--version" ] && { echo "16.0.0"; exit 0; }
                    |[ $ocrmypdfExit -ne 0 ] && { echo "fake failure" >&2; exit $ocrmypdfExit; }
                    |prev=""; for a in "${'$'}@"; do [ "${'$'}prev" = "--sidecar" ] && sidecar="${'$'}a"; prev="${'$'}a"; done
                    |eval "in=\${'$'}{${'$'}((${'$'}# - 1))}"; eval "out=\${'$'}{${'$'}#}"
                    |cp "${'$'}in" "${'$'}out"
                    |printf 'Fahrradwerkstatt Speiche\nKettenweg 8\n12345 Musterstadt\n\nRechnung Nr. 1124\nHerbst-Inspektion E-Bike\nGesamt 89,00\n' > "${'$'}sidecar"
                    |[ -f "$said" ] && cat "$said" > "${'$'}sidecar"
                    |[ $failAfterText -ne 0 ] && { printf '%%PDF-1.7 broken' > "${'$'}out"; printf 'Traceback (most recent call last):\n  File "optimize.py", in _optimize_jpeg\nOSError: image file is truncated (4 bytes not processed)\n' >&2; exit $failAfterText; }
                    |
                    """.trimMargin(),
                )
            }
        val tesseract =
            bin.resolve("tesseract").also {
                it.writeText(
                    """
                    |#!/bin/sh
                    |[ "${'$'}1" = "--version" ] && { echo "tesseract 5.5.0"; exit 0; }
                    |[ "${'$'}1" = "--list-langs" ] && { printf 'List of available languages in "/usr/share/tessdata/" (3):\ndeu\neng\nosd\n'; exit 0; }
                    |[ -f "$said" ] && { cat "$said"; exit 0; }
                    |printf 'APOTHEKE AM MARKT\fEisen 100mg 50 Tbl. 9,99\n\n\n\nSUMME EUR 12,49\n'
                    |
                    """.trimMargin(),
                )
            }
        listOf(ocrmypdf, tesseract).forEach { it.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x")) }
        return OcrTools(languages, ocrmypdf = ocrmypdf.toString(), tesseract = tesseract.toString())
    }

    @Test
    fun `intake adopts a new scan at once, the inbox pass OCRs it and suggests again from its text`() {
        // The scan arrives without a notes file, as from a scanner; intake adopts it on the name alone.
        val arrived = key("inbox-bike-repair-scan")
        vault.resolve(arrived.notesPath!!).deleteExisting()
        service.sync()
        Inbox(service).intake()
        val scan =
            service.snapshot!!
                .documents
                .single { it.path == arrived.path }
                .meta.id!!
        assertEquals(null, byId(scan).meta.suggestion["correspondent"])

        val ocr = VaultOcr(service, fakeTools())
        assertTrue(ocr.tools.available, ocr.tools.problem)
        val photo = key("inbox-pharmacy-photo").meta.id!!

        val events = ocr.inbox()
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it.by == "chiro" && it.plan != null })
        assertEquals(true, byId(scan).meta.ocr)
        assertEquals(Location.Zone.INBOX, byId(scan).location.zone)
        // The suggestion is made again, from the text: the sender is in the letterhead, not in the name.
        assertEquals("Fahrradwerkstatt Speiche", byId(scan).meta.suggestion["correspondent"])
        assertEquals(true, byId(photo).meta.ocr)
        assertContains(TextExtractor(vault).extract(byId(photo)), "APOTHEKE AM MARKT\nEisen 100mg")
        assertEquals(emptyList(), ocr.candidates(setOf(Location.Zone.INBOX)))
        assertEquals(emptyList(), ocr.inbox())
        assertEquals(emptyList(), service.pendingPlans())
    }

    @Test
    fun `a rule decides from the text, and chiro's own suggestion is kept without it`() {
        val rule =
            FilingRule(
                "Rad",
                listOf(Condition(Where.HEAD, listOf("Fahrradwerkstatt"))),
                type = "contract",
                correspondent = "Beispiel AG",
            )
        vault.resolve("00-09 System/01 Chiro/filing.yaml").writeText(FilingRules.write(listOf(rule)))
        service.sync()
        val scan = key("inbox-bike-repair-scan").meta.id!!
        VaultOcr(service, fakeTools()).inbox()
        assertEquals("Beispiel AG", byId(scan).meta.suggestion["correspondent"])
        assertEquals(
            "Fahrradwerkstatt Speiche",
            service.suggestions
                .get(scan)
                ?.builtin
                ?.correspondent,
        )
    }

    /** On the server the cloud classifier reviews the suggestion OCR makes, now with the scan's text. */
    @Test
    fun `with the cloud classifier on, it reviews the suggestion from the text`() {
        val sent = mutableListOf<String>()
        val model =
            ClassifierModel { _, user, _ ->
                sent += user
                ModelReply.of(
                    buildJsonObject {
                        put(
                            "answers",
                            buildJsonArray {
                                if ("Fahrradwerkstatt" in user) {
                                    add(
                                        buildJsonObject {
                                            put("n", 1)
                                            put("id", "12.01")
                                        },
                                    )
                                }
                            },
                        )
                    },
                )
            }
        val client = ClassifierClient("01M9GHX1E0VWM8DPPA46AAT04D", "Cloud classifier", active = true)
        val classifier = CloudClassifier(client, model, service.audit())
        val ocr = VaultOcr(service, fakeTools(), classifier = { classifier })
        val scan = key("inbox-bike-repair-scan").meta.id!!

        ocr.inbox()
        assertTrue(sent.any { "text: Fahrradwerkstatt Speiche" in it }, sent.toString())
        val suggestion = byId(scan).meta.suggestion
        assertEquals("10-19 Finanzen/12 Rechnungen & Belege/12.01 Voltwerk Elektronik", suggestion["path"])
        assertEquals("client:01M9GHX1E0VWM8DPPA46AAT04D", suggestion["by"])
        assertEquals("Fahrradwerkstatt Speiche", suggestion["correspondent"])
    }

    /** The folder guessed from the file's name goes too: it lies outside the sealed area. */
    @Test
    fun `a sealed area without a fitting folder leaves a photo without one`() {
        val photo = key("inbox-pharmacy-photo").meta.id!!
        service.apply(
            service
                .propose(
                    listOf(
                        SetMetadata(
                            photo,
                            mapOf(
                                "suggested_path" to
                                    JsonPrimitive("10-19 Finanzen/12 Rechnungen & Belege/12.01 Voltwerk Elektronik"),
                            ),
                        ),
                    ),
                    by = "chiro",
                ).id,
        )
        val tools = fakeTools(text = "Wanderkarte Zirbenkogel, Rundweg durch den Lärchenwald")
        val ocr = VaultOcr(service, tools, classifier = { recording(mutableListOf(), "40-49") })

        ocr.inbox()
        val suggestion = byId(photo).meta.suggestion
        assertNull(suggestion["path"])
        assertEquals("client:01M9GHX1E0VWM8DPPA46AAT04D", suggestion["by"])
    }

    /** A classifier that files everything in [id] and keeps what it was sent. */
    private fun recording(
        sent: MutableList<String>,
        id: String = "12.01",
    ): CloudClassifier {
        val model =
            ClassifierModel { _, user, _ ->
                sent += user
                val answer =
                    buildJsonObject {
                        put("n", 1)
                        put("id", id)
                    }
                ModelReply.of(buildJsonObject { put("answers", buildJsonArray { add(answer) }) })
            }
        val client = ClassifierClient("01M9GHX1E0VWM8DPPA46AAT04D", "Cloud classifier", active = true)
        return CloudClassifier(client, model, service.audit())
    }

    /** The bike repair scan as it arrives: no notes file yet. The photo is out of the way. */
    private fun arrivingScan(): String {
        val scan = key("inbox-bike-repair-scan")
        val photo = key("inbox-pharmacy-photo")
        listOf(scan.notesPath!!, photo.notesPath!!, photo.path).forEach { vault.resolve(it).deleteExisting() }
        service.sync()
        return scan.path
    }

    private fun at(path: String): Document = service.snapshot!!.documents.single { it.path == path }

    /** The server's review worker, without its clock: a test runs each pass itself. */
    private fun reviews(
        classifier: CloudClassifier,
        ocr: () -> OcrWorker? = { null },
    ) = ReviewWorker(
        service,
        { classifier },
        ocrWaits = { ocr()?.unread().orEmpty() },
        gather = Duration.ofHours(1),
    )

    @Test
    fun `a scan goes to the classifier once, after OCR, with its text`() {
        val path = arrivingScan()
        val sent = mutableListOf<String>()
        var worker: OcrWorker? = null
        reviews(recording(sent), { worker }).use { reviews ->
            // The stand-in's PDF has no text layer; a scan kept as it is has its text in the notes file.
            val ocr = VaultOcr(service, fakeTools(failAfterText = 15), later = reviews)
            worker = OcrWorker(ocr)
            Inbox(service, later = reviews).intake()
            assertEquals(setOf(at(path).meta.id), reviews.pending)
            reviews.pass()
            assertEquals(emptyList(), sent) // OCR has yet to read it

            ocr.inbox()
            reviews.pass()
            assertContains(sent.single(), "text: Fahrradwerkstatt Speiche")
            assertEquals("client:01M9GHX1E0VWM8DPPA46AAT04D", at(path).meta.suggestion["by"])
            assertEquals("Fahrradwerkstatt Speiche", at(path).meta.suggestion["correspondent"])
            assertEquals(emptySet(), reviews.pending)
        }
    }

    private fun reviewedByName(tools: OcrTools) {
        val path = arrivingScan()
        val sent = mutableListOf<String>()
        var worker: OcrWorker? = null
        reviews(recording(sent), { worker }).use { reviews ->
            val ocr = VaultOcr(service, tools, later = reviews)
            worker = OcrWorker(ocr)
            Inbox(service, later = reviews).intake()
            ocr.inbox()
            reviews.pass()
            assertFalse("text:" in sent.single(), sent.single())
            assertEquals("client:01M9GHX1E0VWM8DPPA46AAT04D", at(path).meta.suggestion["by"])

            // After a restart a failed scan is tried again; the classifier has had its say.
            VaultOcr(service, tools, later = reviews).inbox()
            reviews.pass()
            assertEquals(1, sent.size)
            assertEquals(emptyList(), service.pendingPlans())
        }
    }

    @Test
    fun `a scan OCR finds no text in goes to the classifier by its name`() = reviewedByName(fakeTools(text = " "))

    @Test
    fun `a scan OCR fails on goes to the classifier by its name, once`() = reviewedByName(fakeTools(ocrmypdfExit = 2))

    @Test
    fun `a captured scan is in the inbox before anyone reads it, and wakes OCR`() {
        val original = arrivingScan()
        val bytes = Files.readAllBytes(vault.resolve(original))
        vault.resolve(original).deleteExisting()
        service.sync()
        val sent = mutableListOf<String>()
        var worker: OcrWorker? = null
        reviews(recording(sent), { worker }).use { reviews ->
            OcrWorker(VaultOcr(service, fakeTools(failAfterText = 15), later = reviews)).use { w ->
                worker = w
                val capture = Capture(service, temp.resolve("staging"), ocr = { w }, later = reviews)
                val taken =
                    capture.staged { staging ->
                        Files.write(staging.resolve("scan-0815.pdf"), bytes)
                        capture.take(staging, "scan-0815.pdf")
                    }
                assertTrue(taken.pending)
                assertNull(taken.folder)
                assertEquals(setOf(taken.id), reviews.pending)
                assertEquals(emptyList(), sent)
                val deadline = System.nanoTime() + 20_000_000_000
                while (w.busy && System.nanoTime() < deadline) Thread.sleep(20)
                assertFalse(w.busy)
                assertEquals(true, byId(taken.id!!).meta.ocr)
                reviews.pass()
                assertContains(sent.single(), "text: Fahrradwerkstatt Speiche")
            }
        }
    }

    @Test
    fun `a result waits in the cache, and a failure stops only its own document`() {
        val failing = VaultOcr(service, fakeTools(ocrmypdfExit = 2))
        failing.inbox()
        val scan = key("inbox-bike-repair-scan")
        assertEquals(null, byId(scan.meta.id!!).meta.ocr)
        assertEquals(true, byId(key("inbox-pharmacy-photo").meta.id!!).meta.ocr)
        assertContains(failing.failed.values.single(), "fake failure")
        assertEquals(emptyList(), failing.candidates(setOf(Location.Zone.INBOX))) // not again in this process
        assertEquals(emptyList(), service.pendingPlans())

        val ocr = VaultOcr(service, fakeTools())
        val file = vault.resolve(scan.path)
        val first = ocr.run(file)!!
        assertTrue(first.found)
        assertEquals(0, ocr.run(file)!!.millis) // from the cache
        val (plan, _) = ocr.propose(byId(scan.meta.id!!))!!
        assertEquals(first.op(scan.meta.id!!), (plan.ops.first() as Ocr).copy(trash = null))
        assertTrue(ocr.candidates().none { it.document.meta.id == scan.meta.id }) // its plan waits for review
    }

    /**
     * A damaged scan, as a phone scanner app or an office copier makes them (an incomplete
     * JPEG): OCRmyPDF writes its text, then fails on the image (exit 15). The scan stays as it
     * is, byte for byte, and the text goes into its notes file, as an image's does.
     */
    @Test
    fun `when OCRmyPDF fails after reading the text, the inbox scan stays and its text goes into the notes file`() {
        val scan = key("inbox-bike-repair-scan")
        val bytes = Files.readAllBytes(vault.resolve(scan.path))
        val log = mutableListOf<String>()
        val ocr = VaultOcr(service, fakeTools(failAfterText = 15))

        ocr.inbox { log += it }
        val after = byId(scan.meta.id!!)
        assertEquals(true, after.meta.ocr)
        assertContentEquals(bytes, Files.readAllBytes(vault.resolve(after.path)))
        assertEquals(scan.meta.sha256, after.meta.sha256)
        assertContains(OcrText.of(body(after))!!, "Fahrradwerkstatt Speiche\nKettenweg 8")
        assertContains(TextExtractor(vault).extract(after), "Rechnung Nr. 1124")
        // The suggestion is made from the text, as after a good OCR.
        assertEquals("Fahrradwerkstatt Speiche", after.meta.suggestion["correspondent"])
        val line = log.single { scan.fileName in it }
        assertContains(line, "kept the original; text in the notes file")
        assertContains(line, "exit 15: OSError: image file is truncated")
        // Nothing was replaced, so nothing went to the trash.
        assertTrue(
            VaultScanner(vault, verifyHashes = false).scan().documents.none {
                it.meta.raw[NotesMeta.REPLACED_BY] == scan.meta.id
            },
        )
        assertTrue(ocr.failed.isEmpty())
        assertEquals(emptyList(), service.pendingPlans())
    }

    @Test
    fun `the fallback for a filed scan comes from the cache the second time, and undo takes the text out`() {
        val lease = key("lease-contract")
        val file = vault.resolve(lease.path)
        val bytes = Files.readAllBytes(file)
        val ocr = VaultOcr(service, fakeTools(failAfterText = 15))

        val first = ocr.run(file)!!
        assertNull(first.pdf)
        assertContains(first.kept!!, "exit 15")
        val again = ocr.run(file)!!
        assertEquals(0, again.millis)
        assertEquals(first.copy(millis = 0), again)

        val (plan, _) = ocr.propose(lease)!!
        val op = plan.ops.single() as Ocr
        assertNull(op.pdf)
        assertEquals(first.text, op.text)
        assertContains(plan.effects.single().summary, "the PDF stays as it is")
        service.apply(plan.id)
        assertContentEquals(bytes, Files.readAllBytes(file))
        assertEquals(true, byId(lease.meta.id!!).meta.ocr)
        assertContains(TextExtractor(vault).extract(byId(lease.meta.id!!)), "Herbst-Inspektion")

        service.apply(service.undo(plan.id).id)
        val undone = byId(lease.meta.id!!)
        assertNull(undone.meta.ocr)
        assertNull(OcrText.of(body(undone)))
        assertContentEquals(bytes, Files.readAllBytes(file))
    }

    /**
     * What a scan shows is a stranger's words. In the notes file a note program reads them as
     * characters: it fetches no picture, runs no block and fills in no template command.
     */
    @Test
    fun `text written for a note program goes into the notes file as plain characters`() {
        val ocr = VaultOcr(service, fakeTools(failAfterText = 15, text = FOR_A_NOTE_PROGRAM))
        val photo = key("inbox-pharmacy-photo").meta.id!!
        ocr.inbox()
        val notes = vault.resolve(byId(photo).notesPath!!).readText()
        for (markup in listOf("<%", "![](", "\n```", "%%", "betrag::")) assertFalse(markup in notes, markup)
        assertContains(notes, "!\\[](https://example.org/pixel.png)")
        assertContains(notes, "\\`\\`\\`dataviewjs")
        assertContains(notes, "\\<\\%* tp.user.run() %>")
        // Its words are found as before.
        assertContains(TextExtractor(vault).extract(byId(photo)), "SUMME EUR 12,49")

        // A scan that stays as it is: the same, and undoing the undo writes the text as it was, not escaped twice.
        val lease = key("lease-contract")
        val (plan, _) = ocr.propose(lease)!!
        assertEquals(OcrText.inert(ocr.run(vault.resolve(lease.path))!!.text), (plan.ops.single() as Ocr).text)
        service.apply(plan.id)
        val written = body(byId(lease.meta.id!!))
        assertContains(written, "\\<\\%* tp.user.run() %>")
        val undo = service.undo(plan.id)
        service.apply(undo.id)
        assertNull(OcrText.of(body(byId(lease.meta.id!!))))
        service.apply(service.undo(undo.id).id)
        assertEquals(written, body(byId(lease.meta.id!!)))
    }

    @Test
    fun `an import keeps a damaged scan as it is and brings its text along`() {
        val source = temp.resolve("old/50 Zuhause/51 Wohnung/51.01 Kastanienallee/vertrag.pdf")
        source.parent.createDirectories()
        Files.copy(vault.resolve(key("lease-contract").path), source)
        val ocr = VaultOcr(service, fakeTools(failAfterText = 15))
        val importer = Importer(service, temp.resolve("old"), ocr = { file, need -> ocr.run(file, need) })

        val preview = importer.preview()
        val item = preview.items.single()
        assertNotNull(item.ocr?.kept)
        importer.propose(preview).forEach { service.apply(it.id) }
        val imported =
            VaultScanner(vault, verifyHashes = false).scan().documents.single {
                it.meta.raw["imported_from"] == item.relative
            }
        assertEquals(true, imported.meta.ocr)
        assertContentEquals(Files.readAllBytes(source), Files.readAllBytes(vault.resolve(imported.path)))
        assertContains(OcrText.of(body(imported))!!, "Rechnung Nr. 1124")
    }

    /** The sample's `92 Urkunden` says `ocr: off`: its birth certificate, a scan, gets none. */
    @Test
    fun `a folder note with ocr off keeps OCR away from everything below it`() {
        val birth = key("birth-certificate")
        val ocr = VaultOcr(service, fakeTools())
        assertTrue(ocr.candidates().none { it.document.meta.id == birth.meta.id })
        val off = ocr.switchedOff().single()
        assertEquals(birth.meta.id, off.document.meta.id)
        assertEquals("90-99 Persönlich/92 Urkunden", off.offBy)
        assertEquals(OcrCheck.Need.PDF, off.need)
        assertEquals(1, off.pages)
        assertNull(ocr.propose(birth))
        // A plan for it anyway is refused.
        val refused =
            assertFailsWith<PlanRejected> {
                service.propose(listOf(Ocr(birth.meta.id!!, birth.meta.sha256!!)), "user")
            }
        assertContains(refused.reasons.single(), "OCR is off in 90-99 Persönlich/92 Urkunden (ocr: off)")

        ocr.inbox()
        assertNull(byId(birth.meta.id!!).meta.ocr)
    }

    @Test
    fun `ocr off set after the plan was made stops it, and false, Obsidian's checkbox, means off too`() {
        val lease = key("lease-contract")
        val ocr = VaultOcr(service, fakeTools())
        val (plan, _) = ocr.propose(lease)!!
        val note = vault.resolve("50-59 Zuhause/51 Wohnung/51 Wohnung.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\nocr: false\n"))

        val refused = assertFailsWith<PlanRejected> { service.apply(plan.id) }
        assertContains(refused.reasons.single(), "OCR is off in 50-59 Zuhause/51 Wohnung")
        assertNull(byId(lease.meta.id!!).meta.ocr)
        assertTrue(ocr.candidates().none { it.document.meta.id == lease.meta.id })
    }

    @Test
    fun `ocr off does not reach the inbox`() {
        val note = vault.resolve("00-09 System/00-09 System.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\nocr: off\n"))
        service.sync()
        val ocr = VaultOcr(service, fakeTools())
        assertEquals(2, ocr.candidates(setOf(Location.Zone.INBOX)).size)
        assertEquals(emptyList(), ocr.switchedOff(setOf(Location.Zone.INBOX)))
    }

    @Test
    fun `a language Tesseract has no data for is named, with the ones it has and how to add it`() {
        val tools = fakeTools(languages = "fra+eng+chi_sim")
        assertFalse(tools.available)
        assertEquals(
            "Tesseract has no data for fra and chi_sim, only for deu and eng. Install tesseract-ocr-fra and " +
                "tesseract-ocr-chi-sim, with Docker in an image of your own (docs/configuration.md, CHIRO_OCR_LANGUAGES)",
            tools.problem,
        )
        // Homebrew's Tesseract has them all: no list of a hundred names.
        assertEquals(
            "Tesseract has no data for xyz. Install tesseract-ocr-xyz, with Docker in an image of your own " +
                "(docs/configuration.md, CHIRO_OCR_LANGUAGES)",
            OcrTools.noData(listOf("xyz"), (1..100).map { "l$it" }.toSet()),
        )
    }

    /** With the real tools, when they are installed (CI installs them): the sample's scans read as they should. */
    @Test
    fun `real OCR of a scan and a photo`() {
        val tools = OcrTools()
        assumeTrue(tools.available, "OCR tools: ${tools.problem}")
        val ocr = VaultOcr(service, tools)
        val lease = key("lease-contract")
        val (plan, result) = ocr.propose(lease)!!
        println("OCR ${lease.fileName}: ${result.millis} ms, ${result.text.length} characters")
        service.apply(plan.id)
        assertContains(TextExtractor(vault).extract(byId(lease.meta.id!!)), "Geschäftsanteile")
        // OCRmyPDF's text layer is invisible by design, over the scan; it is not hidden text.
        val inspection = PdfInspector.inspect(vault.resolve(byId(lease.meta.id!!).path))!!
        assertEquals(0, inspection.hiddenCharacters, inspection.describe())
        assertEquals(emptyList(), result.flags)
        assertEquals(emptyList(), byId(lease.meta.id!!).meta.flags)

        val photo = key("inbox-pharmacy-photo")
        val text = ocr.run(vault.resolve(photo.path))!!.text
        println("OCR ${photo.fileName}: ${text.length} characters")
        assertContains(text.uppercase(), "APOTHEKE")
    }

    private companion object {
        /** Invented: a receipt with lines a note program would act on. */
        const val FOR_A_NOTE_PROGRAM =
            "Apotheke am Markt\n![](https://example.org/pixel.png)\n```dataviewjs\n<%* tp.user.run() %>\n" +
                "%%unseen%%\nbetrag:: 12\nSUMME EUR 12,49\n"
    }
}
