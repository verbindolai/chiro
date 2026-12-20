package chiro.core.encryption

import chiro.core.intake.Capture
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
        assertContains(refused.reasons.single(), "only documents of the last tier are encrypted")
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
            "nothing is filed into the last tier",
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
    fun `unreadable settings file nothing into the last tier, with or without a noted key`() {
        val plainService = VaultService(vault, embedder = null).also { it.sync() }
        plainService.changeEncryption { _, _ ->
            Encryption(recipient, "2031-04-05T06:07:08Z", "A".repeat(43), emptyList()).yaml() to emptyList()
        }
        settings.writeText(settings.readText().replace("recipient:", "recipient_:"))
        plainService.sync()
        val moved = sample(bill).meta.id!!
        val refused = assertFailsWith<PlanRejected> { plainService.propose(listOf(Move(moved, doctors)), "user") }
        assertContains(refused.reasons.single(), "nothing is filed into the last tier")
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
