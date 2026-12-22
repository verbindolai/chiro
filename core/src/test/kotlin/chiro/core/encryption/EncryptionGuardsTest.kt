package chiro.core.encryption

import chiro.core.intake.Capture
import chiro.core.journal.AuditLog
import chiro.core.journal.AuditRecord
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.plan.CreateNote
import chiro.core.plan.Decrypt
import chiro.core.plan.EditNote
import chiro.core.plan.Encrypt
import chiro.core.plan.Move
import chiro.core.plan.Ocr
import chiro.core.plan.Op
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.Trash
import chiro.core.plan.Unocr
import chiro.core.policy.Policies
import chiro.core.service.Doctor
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What encryption must hold against: plain copies that outlive it (the trash, the undo log, the
 * texts a model was sent), an `encryption.yaml` that is no longer the owner's, and a plan that
 * breaks off in the middle.
 */
class EncryptionGuardsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-encryption-guards")
    private val vault: Path =
        temp.resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively() // what a local run of chiro left there
        }

    /** Outside the vault, as the data folder is. */
    private val pin = KeyPin(temp.resolve("data/encryption-key"))
    private val service = VaultService(vault, embedder = null, keyPin = pin).also { it.sync() }
    private val alerts = mutableListOf<String>()

    private val identity = Age.generateIdentity()
    private val recipient = Age.recipientOf(identity)

    private val letter = "doctor-letter-blood-test"
    private val bill = "electricity-annual-2025"
    private val doctors = "40-49 Gesundheit/42 Arztbriefe & Befunde/42.01 Hausarztpraxis Dr. Roth"
    private val power = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val settings: Path get() = vault.resolve("00-09 System/01 Chiro/${Encryption.FILE}")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun scan() = VaultScanner(vault, verifyHashes = false).scan()

    private fun sample(key: String): Document = scan().documents.single { it.meta.raw["sample"] == key }

    private fun doc(id: String): Document = scan().documents.single { it.meta.id == id }

    private fun hash(path: String) = VaultScanner.sha256(vault.resolve(path))

    private fun turnOn(to: String = recipient) {
        service.changeEncryption { text, _ ->
            assertNull(text)
            Encryption(to, "2031-04-05T06:07:08Z", "A".repeat(43), emptyList()).yaml() to
                listOf(JournalEvent(type = JournalEvent.ENCRYPTION_CHANGED, by = "user", change = "on"))
        }
        service.sync()
    }

    private fun apply(vararg ops: Op): String = service.propose(ops.toList(), "user").id.also { service.applyPlan(it) }

    /** What the owner's browser does for a plan that decrypts: every file of it, decrypted with the key. */
    private fun stage(plan: String) {
        for (op in service.plan(plan)!!.ops.filterIsInstance<Decrypt>()) {
            val plain = Age.decrypt(vault.resolve(doc(op.doc).path).readBytes(), identity)
            service.stageDecrypted(plan, op.doc, plain.inputStream())
        }
    }

    /** Every file below the vault folder, the trash and chiro's cache included, with these bytes. */
    private fun copiesOf(sha256: String): List<Path> =
        Files.walk(vault).use { files ->
            files.filter { it.isRegularFile() && VaultScanner.sha256(it) == sha256 }.toList()
        }

    /** What OCRmyPDF would leave in `.chiro/ocr/`: a PDF whose text layer says [text]. */
    private fun ocrResult(
        input: String,
        text: String,
    ): String {
        val path = "${PlanEngine.OCR_STAGING}/$input.pdf"
        vault.resolve(path).parent.createDirectories()
        PDDocument().use { pdf ->
            val page = PDPage().also { pdf.addPage(it) }
            PDPageContentStream(pdf, page).use {
                it.beginText()
                it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                it.newLineAtOffset(72f, 700f)
                it.showText(text)
                it.endText()
            }
            pdf.save(vault.resolve(path).toFile())
        }
        return path
    }

    private fun doctor(): Doctor.Result =
        scan().let {
            Doctor(vault, it, Policies.of(it), pdfs = false, keyPin = pin).check()
        }

    @Test
    fun `the scan OCR replaced is encrypted with its document, and decrypted with it`() {
        turnOn()
        val lease = sample("lease-contract")
        val id = lease.meta.id!!
        val scanHash = hash(lease.path)
        val ocr = apply(Ocr(id, scanHash, pdf = ocrResult(scanHash, "Drei Geschaeftsanteile zu je 500 EUR")))
        val scanned = scan().documents.single { it.meta.raw[NotesMeta.REPLACED_BY] == id }
        val pdfHash = hash(doc(id).path)
        assertEquals(scanHash, hash(scanned.path), "the scan waits in the trash, plain")

        // Into the last tier: the document and the scan it once was.
        val into = service.propose(listOf(Move(id, doctors)), "user")
        assertEquals(listOf(Move(id, doctors), Encrypt(id), Encrypt(scanned.meta.id!!)), into.ops)
        service.applyPlan(into.id)
        assertTrue(doc(id).encrypted)
        val sealedScan = doc(scanned.meta.id!!)
        assertTrue(sealedScan.encrypted)
        assertEquals(Location.Zone.TRASH, sealedScan.location.zone)
        assertEquals(id, sealedScan.meta.raw[NotesMeta.REPLACED_BY], "it still is the document's earlier file")
        assertEquals(emptyList(), copiesOf(scanHash), "no plain copy of the scan is left anywhere under the vault")
        assertEquals(emptyList(), copiesOf(pdfHash))
        assertContentEquals(scanHash, Age.decrypt(vault.resolve(sealedScan.path).readBytes(), identity))

        // OCR is not undone on an encrypted document: the plain scan would come back under its name.
        val refused = assertFailsWith<PlanRejected> { service.undo(ocr) }
        assertContains(refused.reasons.single(), "is encrypted")

        // Out again: both come back, and then the OCR can be undone as before.
        val out = service.propose(listOf(Move(id, lease.location.folder)), "user")
        assertEquals(listOf(Move(id, lease.location.folder), Decrypt(id), Decrypt(scanned.meta.id!!)), out.ops)
        stage(out.id)
        service.applyPlan(out.id)
        assertFalse(doc(id).encrypted)
        assertFalse(doc(scanned.meta.id!!).encrypted)
        assertEquals(scanHash, hash(doc(scanned.meta.id!!).path))
        val undo = service.undo(ocr)
        assertTrue(undo.ops.single() is Unocr)
        service.applyPlan(undo.id)
        assertEquals(scanHash, hash(doc(id).path))
    }

    private fun assertContentEquals(
        sha256: String,
        bytes: ByteArray,
    ) {
        val file = temp.resolve("decrypted").also { it.writeBytes(bytes) }
        assertEquals(sha256, VaultScanner.sha256(file))
        file.deleteExisting()
    }

    @Test
    fun `a scan whose document is already encrypted is found by the doctor and by the owner's plan`() {
        val lease = sample("lease-contract")
        val id = lease.meta.id!!
        val scanHash = hash(lease.path)
        // Before encryption came: OCR, and the document filed where the last tier is.
        apply(Ocr(id, scanHash, pdf = ocrResult(scanHash, "Drei Geschaeftsanteile zu je 500 EUR")))
        apply(Move(id, doctors))
        val scanned = scan().documents.single { it.meta.raw[NotesMeta.REPLACED_BY] == id }
        turnOn()

        val sealed = scan().let { Sealed.of(it, Policies.of(it)!!) }
        assertEquals(listOf(scanned.meta.id), sealed.trashed.map { it.meta.id })
        assertTrue(sealed.plain.any { it.meta.id == scanned.meta.id }, "the owner's plan takes it")
        assertTrue(
            doctor().problems.any { it.code == Problem.Code.NOT_ENCRYPTED && it.path == scanned.path },
            "the doctor names it, as a problem",
        )

        apply(*sealed.plain.map { Encrypt(it.meta.id!!) }.toTypedArray())
        assertEquals(emptyList(), copiesOf(scanHash))
        assertTrue(doctor().problems.none { it.code == Problem.Code.NOT_ENCRYPTED })
    }

    @Test
    fun `a document trashed from the last tier is encrypted where it lies, one from elsewhere is not`() {
        val sealedId = sample(letter).meta.id!!
        val openId = sample(bill).meta.id!!
        val letterHash = hash(doc(sealedId).path)
        apply(Trash(sealedId), Trash(openId))
        turnOn()

        val sealed = scan().let { Sealed.of(it, Policies.of(it)!!) }
        assertEquals(listOf(sealedId), sealed.trashed.map { it.meta.id })
        assertTrue(doctor().problems.any { it.code == Problem.Code.NOT_ENCRYPTED && it.path == doc(sealedId).path })

        val refused = assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(openId)), "user") }
        assertContains(refused.reasons.single(), "in the trash and was not in")

        apply(Encrypt(sealedId))
        val trashed = doc(sealedId)
        assertTrue(trashed.encrypted)
        assertEquals(Location.Zone.TRASH, trashed.location.zone)
        assertEquals(doctors, trashed.meta.trashedFrom, "it is restored to where it was")
        assertEquals(emptyList(), copiesOf(letterHash))
    }

    @Test
    fun `taking a document out and decrypting it can be undone`() {
        turnOn()
        val id = sample(letter).meta.id!!
        apply(Encrypt(id))
        val out = service.propose(listOf(Move(id, power)), "user")
        assertEquals(listOf(Move(id, power), Decrypt(id)), out.ops)
        stage(out.id)
        service.applyPlan(out.id)

        // The way back encrypts first and moves after: the tier is the one the whole plan leaves.
        val back = service.undo(out.id)
        assertEquals(listOf(Encrypt(id), Move(id, doctors)), back.ops)
        service.applyPlan(back.id)
        assertTrue(doc(id).encrypted)
        assertTrue(doc(id).path.startsWith(doctors))

        // An encrypt that ends outside the last tier is still refused.
        val other = sample(bill).meta.id!!
        val refused = assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(other)), "user") }
        assertContains(refused.reasons.single(), "does not allow encryption for that tier")
    }

    @Test
    fun `the undo log keeps no text of a note the plan left encrypted`() {
        turnOn()
        val undoLog = vault.resolve("00-09 System/01 Chiro/undo")

        fun logged(): String = undoLog.listDirectoryEntries("*.jsonl").joinToString("\n") { it.readText() }

        // A note written straight into the last tier.
        val created =
            service.propose(
                listOf(CreateNote(doctors, "Befund Schilddruese", "TSH 2,1 mU/l, unauffaellig")),
                "user",
            )
        assertTrue(created.ops.last() is Encrypt)
        service.applyPlan(created.id)
        val id = (created.ops.first() as CreateNote).id!!
        assertTrue(doc(id).encrypted)
        assertFalse(logged().contains("TSH 2,1"), "the note's text is in the undo log")
        assertContains(logged(), "Befund Schilddruese")
        assertEquals(listOf<Op>(Trash(id)), service.undo(created.id).ops, "it is undone as before, without a key")

        // A note rewritten and filed into the last tier by one plan: neither text is kept.
        val note =
            scan().documents.first {
                it.kind == Document.Kind.MARKDOWN &&
                    it.location.zone == Location.Zone.VAULT &&
                    !it.encrypted
            }
        val before = vault.resolve(note.path).readText()
        val marker = "Kontrolle in sechs Wochen, Ferritin 14"
        val earlier = before.lines().last { it.isNotBlank() }
        val rewritten =
            service.propose(
                listOf(EditNote(note.meta.id!!, "# Verlauf\n\n$marker\n"), Move(note.meta.id!!, doctors)),
                "user",
            )
        service.applyPlan(rewritten.id)
        assertTrue(doc(note.meta.id!!).encrypted)
        assertFalse(logged().contains(marker))
        assertFalse(logged().contains(earlier), "the text the plan replaced is in the undo log")
        // The way back says what it cannot bring back.
        val undo = service.undo(rewritten.id)
        assertTrue(undo.ops.none { it is EditNote })
        assertTrue(undo.risks.any { it.contains("does not come back") }, undo.risks.toString())
    }

    @Test
    fun `what earlier plans wrote of a document leaves the undo log when it is encrypted`() {
        turnOn()
        val undoLog = vault.resolve("00-09 System/01 Chiro/undo")

        fun logged(): String = undoLog.listDirectoryEntries("*.jsonl").joinToString("\n") { it.readText() }

        // A photo in the inbox: OCR is a plan of its own, long before the photo is filed.
        val photo = sample("inbox-pharmacy-photo")
        val id = photo.meta.id!!
        val read = "APOTHEKE AM MARKT\nEisen 100mg 50 Tbl. 9,99"
        val ocr =
            service
                .propose(
                    listOf(Ocr(id, hash(photo.path), text = read)),
                    "chiro",
                ).id
                .also { service.applyPlan(it) }
        // A note written and rewritten outside the last tier, and one that stays there.
        val written = service.propose(listOf(CreateNote(power, "Zaehlerstand", "Zaehler 4711: 20311 kWh")), "user")
        service.applyPlan(written.id)
        val note = (written.ops.first() as CreateNote).id!!
        val rewritten = apply(EditNote(note, "Zaehler 4711: 20544 kWh, abgelesen im Keller"))
        val stays = service.propose(listOf(CreateNote(power, "Abschlag", "Abschlag 84 EUR ab April")), "user")
        service.applyPlan(stays.id)
        // On a file, edit_note writes the `## Notes` of its notes file, which stay readable.
        val pdf = sample(bill).meta.id!!
        apply(EditNote(pdf, "Rueckfrage beim Versorger offen"))
        assertContains(logged(), "Eisen 100mg")
        assertContains(logged(), "20311 kWh")
        assertContains(logged(), "20544 kWh")

        // Filed into the last tier, by later plans: what the earlier ones wrote goes from the log.
        apply(Move(id, doctors), Move(note, doctors), Move(pdf, doctors))
        assertTrue(doc(id).encrypted && doc(note).encrypted && doc(pdf).encrypted)
        val log = logged()
        assertFalse(log.contains("Eisen 100mg"), "the photo's recognised text is in the undo log")
        assertFalse(log.contains("20311 kWh"), "the note's first text is in the undo log")
        assertFalse(log.contains("20544 kWh"), "the note's later text is in the undo log")
        assertContains(log, "Abschlag 84 EUR", message = "another document's text is gone too")
        assertContains(log, "Rueckfrage beim Versorger", message = "a file's notes are plain in its notes file anyway")
        assertContains(log, "Zaehlerstand")
        assertEquals(
            undoLog.listDirectoryEntries().size,
            undoLog.listDirectoryEntries("*.jsonl").size,
            "a temporary file is left",
        )

        // The records are there, without the words; the one whose undo would write text back says so.
        val records = service.appliedPlans().associateBy { it.plan }
        assertEquals("", (records.getValue(ocr).ops.single() as Ocr).text)
        assertEquals("", (records.getValue(written.id).ops.first() as CreateNote).body)
        assertFalse(records.getValue(written.id).redacted, "creating is undone by the trash: nothing is lost")
        assertTrue(records.getValue(rewritten).redacted)
        assertTrue(records.getValue(rewritten).inverse.isEmpty())
        assertFalse(records.getValue(stays.id).redacted)
        assertContains(
            assertFailsWith<IllegalArgumentException> { service.undo(rewritten) }.message!!,
            "left the undo log",
        )

        // A record that comes back with its text (a log put back from elsewhere) loses it at the next full sync.
        val month = undoLog.listDirectoryEntries("*.jsonl").single()
        month.writeText(
            month.readText() +
                month
                    .readText()
                    .lines()
                    .first {
                        it.contains(
                            ocr,
                        )
                    }.replace("\"text\":\"\"", "\"text\":\"Eisen 100mg\"") +
                "\n",
        )
        assertContains(logged(), "Eisen 100mg")
        service.sync(full = true)
        assertFalse(logged().contains("Eisen 100mg"))
    }

    @Test
    fun `the texts chiro gave clients about a document go when it is encrypted, and the audit log says so`() {
        turnOn()
        val id = sample(letter).meta.id!!
        val other = sample(bill).meta.id!!
        val audit = service.audit()!!
        val released = vault.resolve("00-09 System/01 Chiro/audit/released")
        val client = "client:${Ulid.next()}"

        fun answer(
            text: String,
            doc: String? = null,
            docs: List<String>? = null,
        ): AuditRecord {
            val request = Ulid.next()
            audit.release(request, text)
            Thread.sleep(2)
            return audit.append(
                AuditRecord(
                    by = client,
                    request = request,
                    tool = if (doc != null) "get_document" else "search",
                    decision = "redacted",
                    doc = doc,
                    docs = docs,
                    releasedSha256 = VaultScanner.sha256(released.resolve("$request.txt")),
                ),
            )
        }
        val read = answer("Ferritin 14 µg/l, [NAME] geb. [DATE]", doc = id)
        val listed = answer("1. Arztbrief Blutbild … Ferritin\n2. Jahresabrechnung", docs = listOf(id, other))
        val about = answer("Jahresabrechnung Strom, [IBAN]", doc = other)
        assertEquals(true, audit.isKept(read))

        val plan = apply(Encrypt(id))
        assertFalse(released.resolve("${read.request}.txt").exists(), "what a client was given of the document is kept")
        assertFalse(released.resolve("${listed.request}.txt").exists(), "a list with a line of the document is kept")
        assertTrue(released.resolve("${about.request}.txt").exists(), "another document's text is gone")
        // The records stay, the client's activity says the text is no longer kept, and one record notes why.
        val records = audit.read()
        assertTrue(records.any { it.request == read.request && it.releasedSha256 == read.releasedSha256 })
        assertEquals(false, audit.isKept(read))
        assertEquals(true, audit.isKept(about))
        val notes = records.filter { it.tool == "encryption" && it.decision == "text removed" }.associateBy { it.doc }
        assertEquals(setOf<String?>(id, other), notes.keys)
        val note = notes.getValue(id)
        assertEquals(2, note.results)
        assertEquals(plan, note.plan)
        assertEquals("user", note.by)
        assertEquals(listOf(AuditLog.ENCRYPTED), note.reasons)
        // The other document's line went with the list: its activity says so too.
        assertEquals(1, notes.getValue(other).results)
        assertEquals(listOf(AuditLog.LISTED_WITH_ENCRYPTED), notes.getValue(other).reasons)

        // Nothing more to remove: no second note, at the next plan or the next full sync.
        service.sync(full = true)
        assertEquals(2, audit.read().count { it.decision == "text removed" })
    }

    @Test
    fun `an encrypted note keeps its readable notes in the undo log, and undoing an earlier edit is refused`() {
        turnOn()
        val undoLog = vault.resolve("00-09 System/01 Chiro/undo")

        fun logged(): String = undoLog.listDirectoryEntries("*.jsonl").joinToString("\n") { it.readText() }

        // A note that began empty, so that the way back from its first text is an empty text.
        val made = service.propose(listOf(CreateNote(power, "Ablesung", "")), "user").also { service.applyPlan(it.id) }
        val id = (made.ops.first() as CreateNote).id!!
        val first = apply(EditNote(id, "Zaehler 0815: 777 kWh"))
        apply(Move(id, doctors))
        assertTrue(doc(id).encrypted)
        assertFalse(logged().contains("777 kWh"))

        // From now on edit_note writes the `## Notes` beside the encrypted file: plain there, and kept here.
        val later = apply(EditNote(id, "Beim Termin mitnehmen"))
        service.sync(full = true)
        assertContains(logged(), "Beim Termin mitnehmen")
        assertFailsWith<IllegalArgumentException> { service.undo(first) }
        assertContains(vault.resolve(doc(id).notesPath!!).readText(), "Beim Termin mitnehmen")
        assertTrue(service.undo(later).ops.single() is EditNote)
    }

    @Test
    fun `a text put back into a log that was read before goes at the next full sync`() {
        turnOn()
        val id =
            sample("inbox-pharmacy-photo").let { photo ->
                apply(Ocr(photo.meta.id!!, hash(photo.path), text = "Eisen 100mg"))
                photo.meta.id!!
            }
        val month = vault.resolve("00-09 System/01 Chiro/undo").listDirectoryEntries("*.jsonl").single()
        val before = month.readText()
        apply(Move(id, doctors))
        assertFalse(month.readText().contains("Eisen 100mg"))
        month.writeText(before)
        service.sync(full = true)
        assertFalse(month.readText().contains("Eisen 100mg"), "a log put back from elsewhere keeps the text")
    }

    @Test
    fun `the texts a model was sent about a document go when it is encrypted`() {
        turnOn()
        val id = sample(letter).meta.id!!
        val other = sample(bill).meta.id!!
        val audit = service.audit()!!
        val sent = vault.resolve(".chiro/sent")
        val chat = Ulid.next()

        fun call(
            docs: List<String>,
            tool: String,
            by: String,
            of: String? = null,
        ): String {
            val request = Ulid.next()
            if (tool != "get_document") {
                audit.keep(request, "what was sent", of)
                audit.keepReply(request, "what came back", of)
            }
            audit.append(AuditRecord(by = by, request = request, tool = tool, decision = "released", docs = docs))
            return request
        }
        // The cloud classifier's calls name their documents.
        val about = call(listOf(id, other), "classify", "chiro")
        val aboutOther = call(listOf(other), "classify", "chiro")
        // A chat: what it sent before it got the document stays, what it sent after goes.
        val early = call(emptyList(), "chat", "client:$chat", of = chat)
        Thread.sleep(2)
        audit.append(
            AuditRecord(
                by = "client:$chat",
                request = Ulid.next(),
                tool = "get_document",
                decision = "released",
                doc = id,
            ),
        )
        Thread.sleep(2)
        val late = call(emptyList(), "chat", "client:$chat", of = chat)

        apply(Encrypt(id))
        assertFalse(sent.resolve("$about.txt").exists())
        assertFalse(sent.resolve("$about.reply.txt").exists())
        assertTrue(sent.resolve("$aboutOther.txt").exists(), "a call about other documents is kept")
        assertTrue(sent.resolve(chat).resolve("$early.txt").exists())
        assertFalse(sent.resolve(chat).resolve("$late.txt").exists())
        assertFalse(sent.resolve(chat).resolve("$late.reply.txt").exists())
    }

    @Test
    fun `chiro encrypts to the key it noted, not to whatever the file says`() {
        service.onEncryptionAlert { alerts += it }
        turnOn()
        assertEquals(recipient, pin.read(), "noted outside the vault when encryption came on")
        assertTrue(alerts.isEmpty(), alerts.toString())
        val id = sample(letter).meta.id!!
        val moved = sample(bill).meta.id!!
        val waiting = service.propose(listOf(Encrypt(id)), "user")

        // Someone with the vault folder puts a key of their own into the file.
        val theirs = Age.recipientOf(Age.generateIdentity())
        val yaml = settings.readText()
        settings.writeText(yaml.replace(recipient, theirs))
        service.sync()
        assertEquals(recipient, pin.read())
        assertContains(alerts.single(), "not the one chiro noted")

        // Nothing is encrypted to it: not by a new plan, not by one that waited, and nothing is filed there plain.
        assertContains(
            assertFailsWith<PlanRejected> {
                service.propose(listOf(Encrypt(id)), "user")
            }.reasons.single(),
            "not the one chiro noted",
        )
        assertFailsWith<PlanRejected> { service.applyPlan(waiting.id) }
        assertFalse(doc(id).encrypted)
        assertContains(
            assertFailsWith<PlanRejected> { service.propose(listOf(Move(moved, doctors)), "user") }.reasons.single(),
            "nothing is filed into an encrypted tier",
        )
        assertTrue(doctor().problems.any { it.code == Problem.Code.ENCRYPTION_KEY })
        service.sync()
        assertEquals(1, alerts.size, "one state is told once")

        // The file gone, or unreadable: the same, each said once.
        settings.deleteExisting()
        service.sync()
        assertContains(alerts.last(), "is gone")
        assertFailsWith<PlanRejected> { service.propose(listOf(Move(moved, doctors)), "user") }
        settings.writeText(yaml.replace("recipient:", "recipient_:"))
        service.sync()
        assertEquals(3, alerts.size)
        assertFailsWith<PlanRejected> { service.propose(listOf(Move(moved, doctors)), "user") }
        // What does not touch the last tier goes on.
        service.propose(listOf(Move(id, doctors)), "user")

        // The owner's file back: everything works again.
        settings.writeText(yaml)
        service.sync()
        assertNull(service.encryptionState().refused)
        service.applyPlan(service.propose(listOf(Move(moved, doctors)), "user").id)
        assertTrue(doc(moved).encrypted)
        assertEquals(recipient, pin.read())
    }

    @Test
    fun `turning off forgets the noted key, and a vault that arrives encrypted has its key noted and told`() {
        turnOn()
        service.changeEncryption { _, _ -> null to emptyList() }
        assertNull(pin.read())
        assertNull(service.encryptionState().settings)

        // A restored vault: the file is there, this server's data folder knows no key yet.
        val yaml = Encryption(recipient, "2031-04-05T06:07:08Z", "A".repeat(43), emptyList()).yaml()
        settings.writeText(yaml)
        service.sync()
        assertNull(pin.read(), "nobody would hear of it: a command notes no key on its own")
        service.onEncryptionAlert { alerts += it }
        service.sync()
        assertEquals(recipient, pin.read())
        assertContains(alerts.single(), "noted its public key")
        service.sync()
        assertEquals(1, alerts.size)
    }

    @Test
    fun `a key that cannot be noted is not turned on, and one that arrives so is told and listed`() {
        // Where the key would be noted is no folder chiro can write.
        val blocked = temp.resolve("not-a-folder").also { it.writeText("in the way") }
        val nowhere = KeyPin(blocked.resolve("encryption-key"))
        val other = VaultService(vault, embedder = null, keyPin = nowhere).also { it.sync() }
        val yaml = Encryption(recipient, "2031-04-05T06:07:08Z", "A".repeat(43), emptyList()).yaml()

        val refused = assertFailsWith<KeyPin.NotNoted> { other.changeEncryption { _, _ -> yaml to emptyList() } }
        assertContains(refused.message!!, "encryption is not turned on")
        assertFalse(settings.exists(), "turned on without a noted key")

        // A vault that arrives with encryption on: it stays on, and the owner hears that nothing guards the file.
        settings.writeText(yaml)
        other.onEncryptionAlert { alerts += it }
        other.sync()
        other.sync()
        assertContains(alerts.single(), "could not note its public key")
        val listed = scan().let { Doctor(vault, it, Policies.of(it), pdfs = false, keyPin = nowhere).check() }.problems
        assertTrue(
            listed.any {
                it.code == Problem.Code.ENCRYPTION_KEY &&
                    it.message.contains("cannot note its public key")
            },
        )
        // Where chiro can write, a key not noted yet is no problem: the server notes it at its next sync.
        assertTrue(doctor().problems.none { it.code == Problem.Code.ENCRYPTION_KEY })
    }

    @Test
    fun `unreadable settings file nothing into the last tier, with or without a noted key`() {
        val plainService = VaultService(vault, embedder = null).also { it.sync() }
        plainService.changeEncryption { _, _ ->
            Encryption(recipient, "2031-04-05T06:07:08Z", "A".repeat(43), emptyList()).yaml() to emptyList()
        }
        settings.writeText(settings.readText().replace("recipient:", "recipient_:"))
        plainService.sync()
        val moved = sample(bill).meta.id!!
        val refused = assertFailsWith<PlanRejected> { plainService.propose(listOf(Move(moved, doctors)), "user") }
        assertContains(refused.reasons.single(), "nothing is filed into an encrypted tier")
        // A move that stays out of the last tier is a move.
        plainService.propose(listOf(Move(sample(letter).meta.id!!, doctors)), "user")
    }

    @Test
    fun `a plan that breaks off leaves the documents it had encrypted as they were`() {
        turnOn()
        val first = sample(letter)
        val id = first.meta.id!!
        val second =
            scan().let { s ->
                Sealed.of(s, Policies.of(s)!!).plain.first {
                    it.meta.id != id &&
                        it.kind == Document.Kind.FILE
                }
            }
        val other = second.meta.id!!
        apply(Encrypt(other))
        val firstHash = hash(first.path)
        val notes = vault.resolve(first.notesPath!!).readText()
        val cipher = hash(doc(other).path)
        // Encrypts one, then decrypts another whose plain file nobody handed over: the second step fails.
        val plan = service.propose(listOf(Encrypt(id), Decrypt(other)), "user")
        assertFailsWith<PlanRejected> { service.applyPlan(plan.id) }

        val back = doc(id)
        assertFalse(back.encrypted)
        assertEquals(first.path, back.path)
        assertEquals(firstHash, hash(back.path))
        assertEquals(notes, vault.resolve(back.notesPath!!).readText())
        assertFalse(vault.resolve(first.path + Document.AGE).exists())
        assertFalse(vault.resolve(first.path + Document.AGE + ".md").exists())
        assertFalse(
            vault.resolve(PlanEngine.ENCRYPT_STAGING).exists(),
            "a plain file is left in chiro's working folder",
        )
        assertEquals(cipher, hash(doc(other).path), "the other document is the encrypted file it was")

        // With the plain file handed over, the same plan goes through.
        stage(plan.id)
        service.applyPlan(plan.id)
        assertTrue(doc(id).encrypted)
        assertFalse(doc(other).encrypted)
        assertFalse(vault.resolve(PlanEngine.ENCRYPT_STAGING).exists())
        assertFalse(vault.resolve(PlanEngine.DECRYPT_STAGING).resolve(plan.id).exists())
    }

    @Test
    fun `what a broken plan set aside goes only when the vault holds the document whole`() {
        turnOn()
        val kept = sample(letter)
        val id = kept.meta.id!!
        val plain = vault.resolve(kept.path).readBytes()
        val staging = vault.resolve(PlanEngine.ENCRYPT_STAGING).resolve(Ulid.next())

        // The plain file set aside, and the document encrypted from these bytes: the copy is not needed.
        apply(Encrypt(id))
        staging.createDirectories().resolve(id).writeBytes(plain)
        service.sync()
        assertFalse(staging.exists())

        // Set aside, and the encrypted file is not in the vault: this may be the only copy.
        val cipher = vault.resolve(doc(id).path)
        val bytes = cipher.readBytes()
        staging.createDirectories().resolve(id).writeBytes(plain)
        cipher.deleteExisting()
        service.sync()
        assertTrue(staging.resolve(id).exists(), "the only copy of the document was deleted")
        assertTrue(
            doctor().problems.any {
                it.code == Problem.Code.ENCRYPTED_FILE &&
                    it.path.startsWith(PlanEngine.ENCRYPT_STAGING)
            },
        )
        cipher.writeBytes(bytes)
        service.sync()
        assertFalse(staging.exists())

        // The other way: an encrypted file a decrypt set aside stays while the vault lacks the document's file.
        val plan = service.propose(listOf(Decrypt(id)), "user")
        stage(plan.id)
        val waiting = vault.resolve(PlanEngine.DECRYPT_STAGING).resolve(plan.id)
        cipher.deleteExisting()
        waiting.resolve("$id${Document.AGE}").writeBytes(bytes)
        service.sync()
        service.reject(plan.id)
        assertFalse(waiting.resolve(id).exists(), "the plain file the browser handed over is gone")
        assertTrue(waiting.resolve("$id${Document.AGE}").exists(), "the only copy of the encrypted file was deleted")
    }

    @Test
    fun `a file put into a folder of the last tier is encrypted when chiro adopts it`() {
        turnOn()
        val file = vault.resolve(doctors).resolve("Befund Langzeit-EKG.txt")
        file.writeText("Sinusrhythmus, keine Pausen ueber 2 s")
        val hash = VaultScanner.sha256(file)
        service.sync()
        val adopted =
            scan().documents.single {
                it.meta.plainSha256 == hash ||
                    it.path == "$doctors/Befund Langzeit-EKG.txt"
            }
        assertTrue(adopted.encrypted, "adopted and left plain in the last tier: ${adopted.path}")
        assertEquals(emptyList(), copiesOf(hash))

        // One that lies beside the ID folders gets no notes file, so no plan can name it: the doctor does.
        val category = doctors.substringBeforeLast('/')
        val loose = vault.resolve(category).resolve("Befund lose.txt").also { it.writeText("Kalium 4,1 mmol/l") }
        service.sync()
        assertTrue(loose.exists())
        val named =
            doctor().problems.filter {
                it.code == Problem.Code.NOT_ENCRYPTED &&
                    it.path == "$category/Befund lose.txt"
            }
        assertContains(named.single().message, "no notes file for it yet")
    }

    @Test
    fun `only the owner hears which document a file that comes in again is`() {
        val capture = Capture(service, temp.resolve("staging"))
        val known = sample(letter)
        val name = "nochmal.pdf"

        fun again(
            by: String,
            origin: String?,
        ): String =
            assertFailsWith<Capture.Refused> {
                capture.staged { staging ->
                    Files.copy(vault.resolve(known.path), staging.resolve(name))
                    capture.take(staging, name, by = by, origin = origin)
                }
            }.message!!
        assertContains(again("user", null), known.meta.title!!)
        val client = again("chiro", "client:${Ulid.next()}")
        assertEquals("chiro has this file already.", client)
        assertFalse(client.contains(known.meta.title!!))
    }
}
