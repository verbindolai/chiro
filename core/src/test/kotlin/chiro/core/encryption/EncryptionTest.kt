package chiro.core.encryption

import chiro.core.intake.Capture
import chiro.core.intake.Filing
import chiro.core.intake.FilingSuggestion
import chiro.core.intake.Inbox
import chiro.core.intake.KeptSuggestion
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.plan.Decrypt
import chiro.core.plan.Encrypt
import chiro.core.plan.Move
import chiro.core.plan.Ocr
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.Rename
import chiro.core.plan.SetMetadata
import chiro.core.plan.Trash
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.Doctor
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncryptionTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-encryption").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively() // what a local run of chiro left there
        }
    private val service = VaultService(vault).also { it.sync() }

    /** The owner's key: made for this test, as the browser makes it. The server never sees it. */
    private val identity = Age.generateIdentity()
    private val recipient = Age.recipientOf(identity)

    private val letter = "doctor-letter-blood-test"
    private val vaccination = "vaccination-influenza-2025"
    private val bill = "electricity-annual-2025"
    private val doctors = "40-49 Gesundheit/42 Arztbriefe & Befunde/42.01 Hausarztpraxis Dr. Roth"
    private val power = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun scan() = VaultScanner(vault, verifyHashes = false).scan()

    private fun id(sampleKey: String): String =
        scan()
            .documents
            .first { it.meta.raw["sample"] == sampleKey }
            .meta.id!!

    private fun doc(id: String): Document = scan().documents.single { it.meta.id == id }

    private fun turnOn(salt: String = "A".repeat(43)) {
        service.changeSystemFile(Encryption.FILE) { text, _ ->
            assertNull(text)
            Encryption(recipient, "2031-04-05T06:07:08Z", salt, emptyList()).yaml() to
                listOf(JournalEvent(type = JournalEvent.ENCRYPTION_CHANGED, by = "user", change = "on"))
        }
        service.sync()
    }

    private fun apply(vararg ops: chiro.core.plan.Op): String =
        service.propose(ops.toList(), "user").id.also { service.applyPlan(it) }

    /** What the owner's browser does for a plan that decrypts: decrypt with the key, hand the file over. */
    private fun stage(
        plan: String,
        id: String,
    ) {
        val plain = Age.decrypt(vault.resolve(doc(id).path).readBytes(), identity)
        service.stageDecrypted(plan, id, plain.inputStream())
    }

    @Test
    fun `encryption yaml is written and read back, and says why it cannot be read`() {
        val wrap =
            PasskeyWrap(
                "Y3JlZGVudGlhbA",
                "Laptop \"work\"",
                "chiro.example.test",
                "2031-04-05T06:07:08Z",
                "bm9uY2Vub25jZW5v",
                "d3JhcHBlZA",
            )
        val settings = Encryption(recipient, "2031-04-05T06:07:08Z", "A".repeat(43), listOf(wrap))
        assertEquals(settings, Encryption.parse(settings.yaml()))
        assertEquals(
            settings.copy(passkeys = emptyList()),
            Encryption.parse(settings.copy(passkeys = emptyList()).yaml()),
        )
        assertFailsWith<IllegalArgumentException> { Encryption.parse("chiro: 0\nrecipient: age1nothing\n") }
        assertFailsWith<IllegalArgumentException> { Encryption.parse(settings.yaml().replace("chiro: 0", "chiro: 7")) }
        assertFailsWith<IllegalArgumentException> { Encryption.parse(settings.yaml().replace("A".repeat(43), "short")) }
        // As the schema says: a nonce is 12 bytes, and the file says when it was made.
        assertFailsWith<IllegalArgumentException> {
            Encryption.parse(
                settings.yaml().replace("bm9uY2Vub25jZW5v", "bm9uY2U"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Encryption.parse(
                settings
                    .yaml()
                    .lines()
                    .filterNot { it.startsWith("created:") }
                    .joinToString("\n"),
            )
        }
        assertTrue(AgeFile.isRecipient(recipient))
        assertFalse(AgeFile.isRecipient(identity))
        assertFalse(AgeFile.isRecipient("age1" + "q".repeat(58)), "a string of the right shape that is no key")
    }

    @Test
    fun `off by default, nothing is encrypted and no plan can encrypt`() {
        assertNull(Encryption.of(service.snapshot!!))
        assertTrue(service.snapshot!!.documents.none { it.encrypted })
        val refused = assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(id(letter))), "user") }
        assertTrue(refused.reasons.single().contains("encryption is off"), refused.reasons.toString())
        // A move into the last tier is a move, as it always was.
        val plan = service.propose(listOf(Move(id(bill), doctors)), "user")
        assertEquals(listOf<chiro.core.plan.Op>(Move(id(bill), doctors)), plan.ops)
    }

    @Test
    fun `a PDF of the last tier becomes an age file only the owner's key opens`() {
        turnOn()
        val id = id(letter)
        val before = doc(id)
        val plain = vault.resolve(before.path).readBytes()
        val plainHash = before.meta.sha256!!
        val problems = scan().problems
        val textCache = vault.resolve(".chiro/text")
        val cachedBefore =
            textCache
                .takeIf { it.exists() }
                ?.toFile()
                ?.list()
                ?.count { it.startsWith(plainHash) } ?: 0

        val plan = service.propose(listOf(Encrypt(id)), "user")
        assertTrue(
            plan.effects
                .single()
                .summary
                .contains("chiro can no longer read it"),
        )
        service.applyPlan(plan.id)

        val after = doc(id)
        assertTrue(after.encrypted)
        assertEquals(before.fileName + ".age", after.fileName)
        assertEquals(before.fileName, after.plainName)
        assertEquals(before.path + ".age.md", after.notesPath)
        assertFalse(vault.resolve(before.path).exists(), "the plain file is gone")
        assertFalse(vault.resolve(before.path + ".md").exists(), "and its notes file has the new name")
        val file = vault.resolve(after.path)
        assertTrue(AgeFile.isAge(file))
        assertContentEquals(
            plain,
            Age.decrypt(file.readBytes(), identity),
            "the age tool's format, opened with the owner's key",
        )
        assertFailsWith<Exception> { Age.decrypt(file.readBytes(), Age.generateIdentity()) }

        val notes = Frontmatter.parse(vault.resolve(after.notesPath!!).readText())!!
        assertEquals("age", notes.data["encrypted"])
        assertEquals(plainHash, notes.data["plain_sha256"])
        assertEquals(VaultScanner.sha256(file), notes.data["sha256"])
        assertEquals(after.fileName, notes.data["file"])
        assertEquals("Arztbrief Blutbild", notes.data["title"], "what the owner wrote about it stays readable")
        assertTrue(notes.body.contains("![[${after.fileName}]]"), notes.body)

        assertFalse(vault.resolve(".chiro/encrypting").exists(), "nothing plain is left in chiro's working folder")
        if (cachedBefore > 0) {
            assertEquals(0, textCache.toFile().list()!!.count { it.startsWith(plainHash) }, "its cached text is gone")
        }
        assertTrue(service.index.search("Blutbild", 5).any { it.key == id }, "found by its title")
        assertEquals(problems, scan().problems)
        assertEquals(
            listOf(JournalEvent.DOCUMENT_ENCRYPTED),
            service
                .journal()!!
                .read()
                .filter { it.plan == plan.id }
                .map { it.type },
        )
    }

    @Test
    fun `an encrypted document is in the last tier whatever its folder says`() {
        turnOn()
        val id = id(letter)
        apply(Encrypt(id))
        val snapshot = scan()
        val policies = Policies.of(snapshot)!!
        val document = snapshot.documents.single { it.meta.id == id }
        val resolution = TierResolver(policies, snapshot.folderNotes, LocalDate.of(2031, 4, 5)).resolve(document)
        assertEquals(policies.serverOnly, resolution.effective)
        assertEquals(policies.serverOnly, resolution.wanted)
        val sealed = Sealed.of(snapshot, policies)
        assertTrue(sealed.encrypted.any { it.meta.id == id })
        assertTrue(sealed.plain.none { it.meta.id == id })
        assertTrue(sealed.plain.isNotEmpty(), "the other documents of the last tier still wait")
        assertTrue(sealed.outside.isEmpty())
    }

    @Test
    fun `decrypting needs the plain file from the owner's browser, checked against the kept hash`() {
        turnOn()
        val id = id(letter)
        val plain = vault.resolve(doc(id).path).readBytes()
        val original = Frontmatter.parse(vault.resolve(doc(id).notesPath!!).readText())!!
        val problems = scan().problems
        apply(Encrypt(id))

        val plan = service.propose(listOf(Decrypt(id)), "user")
        assertTrue(plan.risks.any { it.contains("plain on the server again") }, plan.risks.toString())
        val refused = assertFailsWith<PlanRejected> { service.applyPlan(plan.id) }
        assertTrue(refused.reasons.single().contains("web app"), refused.reasons.toString())
        assertTrue(doc(id).encrypted, "nothing changed")

        assertFailsWith<IllegalArgumentException> {
            service.stageDecrypted(
                plan.id,
                id,
                "not the letter".byteInputStream(),
            )
        }
        assertFailsWith<IllegalArgumentException> { service.stageDecrypted(plan.id, id(bill), plain.inputStream()) }
        assertFailsWith<IllegalArgumentException> {
            service.stageDecrypted(plan.id, id, ByteArray(plain.size * 2 + 4096).inputStream())
        }
        assertFalse(service.decryptedStaged(plan.id, id))
        stage(plan.id, id)
        assertTrue(service.decryptedStaged(plan.id, id))
        service.applyPlan(plan.id)

        val after = doc(id)
        assertFalse(after.encrypted)
        assertContentEquals(plain, vault.resolve(after.path).readBytes())
        val notes = Frontmatter.parse(vault.resolve(after.notesPath!!).readText())!!
        assertEquals(original.data, notes.data, "the notes file says what it said before")
        assertEquals(original.data.keys.toList(), notes.data.keys.toList(), "in the same order")
        assertEquals(original.body, notes.body)
        assertFalse(vault.resolve(after.path + ".age").exists())
        assertFalse(vault.resolve(".chiro/decrypt").resolve(plan.id).exists(), "the handed-over file is not kept")
        assertEquals(problems, scan().problems)
    }

    @Test
    fun `undoing an encryption is a plan that decrypts, and the other way round`() {
        turnOn()
        val id = id(letter)
        val encrypt = apply(Encrypt(id))
        val undo = service.undo(encrypt)
        assertEquals(listOf<chiro.core.plan.Op>(Decrypt(id)), undo.ops)
        stage(undo.id, id)
        service.applyPlan(undo.id)
        assertFalse(doc(id).encrypted)
        val again = service.undo(undo.id)
        assertEquals(listOf<chiro.core.plan.Op>(Encrypt(id)), again.ops)
        service.applyPlan(again.id)
        assertTrue(doc(id).encrypted)
    }

    @Test
    fun `a plan that takes a document into the last tier encrypts it, and one that takes it out decrypts it`() {
        turnOn()
        val id = id(bill)
        val into = service.propose(listOf(Move(id, doctors)), "user")
        assertEquals(listOf(Move(id, doctors), Encrypt(id)), into.ops, "the owner sees the encryption before applying")
        service.applyPlan(into.id)
        assertTrue(doc(id).encrypted)
        assertTrue(doc(id).path.startsWith(doctors))

        val out = service.propose(listOf(Move(id, power)), "user")
        assertEquals(listOf(Move(id, power), Decrypt(id)), out.ops)
        assertFailsWith<PlanRejected> { service.applyPlan(out.id) }
        assertTrue(doc(id).path.startsWith(doctors), "a plan without its plain file changes nothing")
        stage(out.id, id)
        service.applyPlan(out.id)
        assertFalse(doc(id).encrypted)
        assertTrue(doc(id).path.startsWith(power))
    }

    @Test
    fun `a document filed from the inbox into the last tier is encrypted with the filing`() {
        turnOn()
        val waiting =
            scan().documents.first {
                it.location.zone == Location.Zone.INBOX &&
                    it.path.endsWith("Rechnung_8817.pdf")
            }
        val id = waiting.meta.id!!
        // What chiro suggested for it holds its title and sender: gone with the filing too.
        val suggested = vault.resolve(".chiro/suggestions/$id.json")
        val said = FilingSuggestion(null, false, "Belastungs-EKG", null, null, null, emptyList(), 0.0)
        service.suggestions.put(id, KeptSuggestion.of(said, Instant.now()))
        assertTrue(suggested.exists())
        val plan =
            Inbox(
                service,
            ).file(id, Filing(folder = doctors, title = "Befund Belastungs-EKG", date = LocalDate.of(2031, 3, 4)))
        assertEquals(Encrypt(id), plan.ops.last())
        assertTrue(plan.risks.isEmpty(), "the filing form was the review: " + plan.risks)
        service.applyPlan(plan.id)
        val filed = doc(id)
        assertTrue(filed.encrypted)
        assertTrue(filed.path.startsWith(doctors) && filed.fileName.endsWith(".pdf.age"), filed.path)
        assertFalse(vault.resolve(waiting.path).exists())
        assertFalse(suggested.exists())
        assertEquals(
            id,
            service
                .results()!!
                .read()
                .single()
                .doc,
        )
    }

    @Test
    fun `many decrypted documents are one risk, a few are named`() {
        turnOn()
        val all = Sealed.of(scan(), Policies.of(scan())!!).plain.map { it.meta.id!! }
        assertTrue(all.size > PlanEngine.DECRYPTS_NAMED)
        apply(*all.map { Encrypt(it) }.toTypedArray())
        val one = service.propose(listOf(Decrypt(all.first())), "user")
        assertTrue(one.risks.single().startsWith("operation 1 decrypts "), one.risks.toString())
        val many = service.propose(all.map { Decrypt(it) }, "user")
        assertEquals(
            listOf("${all.size} operations decrypt documents: the files are plain on the server again"),
            many.risks,
        )
    }

    @Test
    fun `a document's own tier takes it into the last tier too`() {
        turnOn()
        val id = id(bill)
        val plan = service.propose(listOf(SetMetadata(id, mapOf("tier" to JsonPrimitive("sealed")))), "user")
        assertEquals(Encrypt(id), plan.ops.last())
        service.applyPlan(plan.id)
        assertTrue(doc(id).encrypted)
        assertEquals("sealed", doc(id).meta.raw["tier"])
    }

    @Test
    fun `a client's plan may bring a document into the last tier, and never encrypts or decrypts by itself`() {
        turnOn()
        val id = id(bill)
        val client = "client:01HZX3K7M2N4P6Q8R0S2T4V6W8"
        assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(id(letter))), client) }
        val into = service.propose(listOf(Move(id, doctors)), client)
        assertEquals(listOf(Move(id, doctors), Encrypt(id)), into.ops)
        service.applyPlan(into.id)
        assertTrue(doc(id).encrypted)
        assertFailsWith<PlanRejected> { service.propose(listOf(Decrypt(id)), client) }
        assertFailsWith<PlanRejected> { service.propose(listOf(Decrypt(id)), "chiro") }

        // Moved out by a client, it stays the age file it is, and stays in the last tier: only the
        // owner's key makes it plain again.
        val out = service.propose(listOf(Move(id, power)), client)
        assertEquals(listOf<chiro.core.plan.Op>(Move(id, power)), out.ops)
        service.applyPlan(out.id)
        val snapshot = scan()
        val policies = Policies.of(snapshot)!!
        val moved = snapshot.documents.single { it.meta.id == id }
        assertTrue(moved.encrypted)
        assertTrue(moved.path.startsWith(power))
        val resolution = TierResolver(policies, snapshot.folderNotes, LocalDate.of(2031, 4, 5)).resolve(moved)
        assertEquals(policies.serverOnly, resolution.effective)
        assertTrue(resolution.wanted != policies.serverOnly)
        assertEquals(listOf(id), Sealed.of(snapshot, policies).outside.map { it.meta.id })
    }

    /** Writes `encryption: [value]` into the tier [tier] of policies.yaml, for what it says there or below its `cloud`. */
    private fun allow(
        tier: String,
        value: String,
    ) {
        service.changeSystemFile("policies.yaml") { text, _ ->
            val (before, rest) = text!!.split("  - id: $tier\n").let { it[0] to it[1] }
            val item = rest.lines().takeWhile { it.startsWith("    ") }
            val kept = item.filterNot { it.trim().startsWith("encryption:") } + "    encryption: $value"
            val after = rest.lines().drop(item.size)
            (before + "  - id: $tier\n" + (kept + after).joinToString("\n")) to emptyList()
        }
        service.sync()
    }

    @Test
    fun `policies say which tiers are encrypted, by default the last one alone`() {
        fun of(
            sealed: String = "",
            ask: String = "",
        ) = Policies.parse(
            "chiro: 0\ndefault_tier: ask\ntiers:\n" +
                "  - { id: ask, name: Ask, local: approve, cloud: approve$ask }\n" +
                "  - { id: vault, name: Vault, local: deny, cloud: deny$sealed }\n",
        )
        assertEquals(listOf("vault"), of().encrypted.map { it.id })
        assertEquals(listOf("ask", "vault"), of(ask = ", encryption: allow").encrypted.map { it.id })
        assertEquals(emptyList(), of(sealed = ", encryption: none").encrypted.map { it.id })
        assertFalse(of().encrypts("nowhere"))
        assertFailsWith<IllegalArgumentException> { of(ask = ", encryption: always") }
    }

    @Test
    fun `a more open tier that allows encryption is encrypted too, and releases nothing of it`() {
        allow("ask", "allow")
        val id = id(bill)
        val own = SetMetadata(id, mapOf("tier" to JsonPrimitive("ask")))
        assertEquals(listOf<chiro.core.plan.Op>(own), service.propose(listOf(own), "user").ops, "encryption is off")

        turnOn()
        val plan = service.propose(listOf(own), "user")
        assertEquals(listOf(own, Encrypt(id)), plan.ops)
        service.applyPlan(plan.id)
        val snapshot = scan()
        val policies = Policies.of(snapshot)!!
        val document = snapshot.documents.single { it.meta.id == id }
        assertTrue(document.encrypted)
        val resolution = TierResolver(policies, snapshot.folderNotes, LocalDate.of(2031, 4, 5)).resolve(document)
        assertEquals("ask", resolution.wanted)
        assertEquals(policies.serverOnly, resolution.effective, "no client and no mirror gets it")
        assertEquals(emptyList(), Sealed.of(snapshot, policies).outside)

        // From one encrypted tier to another it stays the file it is; out of both it is decrypted.
        val further = SetMetadata(id, mapOf("tier" to JsonPrimitive("sealed")))
        assertEquals(listOf<chiro.core.plan.Op>(further), service.propose(listOf(further), "user").ops)
        val out = SetMetadata(id, mapOf("tier" to JsonPrimitive("open")))
        assertEquals(listOf(out, Decrypt(id)), service.propose(listOf(out), "user").ops)
    }

    @Test
    fun `the last tier stays plain where the policies do not allow its encryption`() {
        turnOn()
        val encrypted = id(letter)
        apply(Encrypt(encrypted))
        allow("sealed", "none")
        val id = id(bill)
        assertEquals(
            listOf<chiro.core.plan.Op>(Move(id, doctors)),
            service.propose(listOf(Move(id, doctors)), "user").ops,
        )
        assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(id(vaccination))), "user") }
        val sealed = Sealed.of(scan(), Policies.of(scan())!!)
        assertEquals(emptyList(), sealed.plain)
        assertEquals(
            listOf(encrypted),
            sealed.outside.map { it.meta.id },
            "what was encrypted waits for the owner's key",
        )
    }

    @Test
    fun `an encrypted document is renamed, moved within the tier and trashed as it is`() {
        turnOn()
        val id = id(letter)
        apply(Encrypt(id))
        val cipher = vault.resolve(doc(id).path).readBytes()

        apply(Rename(id, "2026-06-03 Dr. Roth - Blutbild.pdf"))
        assertEquals("2026-06-03 Dr. Roth - Blutbild.pdf.age", doc(id).fileName)
        assertEquals(doc(id).path + ".md", doc(id).notesPath)
        assertContentEquals(cipher, vault.resolve(doc(id).path).readBytes())

        val insurer = "40-49 Gesundheit/41 Krankenversicherung/41.01 Allbund Krankenkasse"
        val move = service.propose(listOf(Move(id, insurer)), "user")
        assertEquals(1, move.ops.size, "from one folder of the last tier to another, nothing is decrypted")
        service.applyPlan(move.id)
        assertTrue(doc(id).path.startsWith(insurer))

        assertFailsWith<PlanRejected> {
            service.propose(
                listOf(Ocr(id, input = "0".repeat(64), text = "recognised")),
                "user",
            )
        }
        assertFailsWith<PlanRejected> { service.propose(listOf(Encrypt(id)), "user") }

        val trash = apply(Trash(id))
        assertTrue(doc(id).encrypted, "in the trash it is still the age file")
        service.applyPlan(service.undo(trash).id)
        assertTrue(doc(id).path.startsWith(insurer))
        assertContentEquals(cipher, vault.resolve(doc(id).path).readBytes())
    }

    /** An age file someone else made is a file like any other: encrypted once more, and given back as it was. */
    @Test
    fun `an age file of the owner's own is encrypted again, renamed and decrypted to what it was`() {
        turnOn()
        val inner = "age-encryption.org/v1\nnot chiro's".toByteArray()
        val capture = Capture(service, vault.resolveSibling("staging"))
        val id =
            capture
                .staged { staging ->
                    staging.resolve("Sicherung.age").writeBytes(inner)
                    capture.take(staging, Capture.name("Sicherung.age", owner = true))
                }.id!!
        assertFalse(doc(id).encrypted, "chiro did not encrypt it")

        val filing = Filing(doctors, "Sicherung", LocalDate.of(2026, 6, 3))
        service.applyPlan(Inbox(service).file(id, filing).id)
        assertEquals("2026-06-03 Sicherung.age.age", doc(id).fileName)
        assertEquals("2026-06-03 Sicherung.age", doc(id).plainName)
        assertContentEquals(inner, Age.decrypt(vault.resolve(doc(id).path).readBytes(), identity))
        val found = scan().let { Doctor(vault, it, Policies.of(it)).check() }
        assertTrue((found.problems + found.notices).none { "Sicherung" in it.path }, found.toString())

        // By its own name, or by the whole one.
        apply(Rename(id, "2026-06-03 Kopie.age"))
        assertEquals("2026-06-03 Kopie.age.age", doc(id).fileName)
        apply(Rename(id, "2026-06-03 Archiv.age.age"))
        assertEquals("2026-06-03 Archiv.age.age", doc(id).fileName)

        val out = service.propose(listOf(Move(id, power)), "user")
        stage(out.id, id)
        service.applyPlan(out.id)
        assertEquals("2026-06-03 Archiv.age", doc(id).fileName)
        assertFalse(doc(id).encrypted)
        assertContentEquals(inner, vault.resolve(doc(id).path).readBytes())
    }

    @Test
    fun `an image's recognised text leaves its notes file with the encryption`() {
        turnOn()
        val id = id(vaccination)
        val before = vault.resolve(doc(id).notesPath!!).readText()
        assertTrue(before.contains("## Extracted text"))
        assertTrue(before.contains("Influvac"))
        apply(Encrypt(id))
        val notes = vault.resolve(doc(id).notesPath!!).readText()
        assertFalse(notes.contains("Influvac"), "what chiro read from the image is not kept beside the encrypted file")
        assertFalse(notes.contains("## Extracted text"))
        assertNull(Frontmatter.parse(notes)!!.data["ocr"])
        assertTrue(notes.contains("## Notes"))
        assertTrue(
            service.index.search("Influvac", 5).none { it.key == id },
            "and the index no longer finds it by that text",
        )
    }

    @Test
    fun `a Markdown note is encrypted with a notes file beside it and comes back as it was`() {
        turnOn()
        val problems = scan().problems
        val note =
            scan().documents.first {
                it.kind == Document.Kind.MARKDOWN &&
                    it.path.contains("94.01 Passwortmanager")
            }
        val id = note.meta.id!!
        val text = vault.resolve(note.path).readText()
        val encrypt = apply(Encrypt(id))

        val after = doc(id)
        assertTrue(after.encrypted)
        assertEquals(note.fileName + ".age", after.fileName)
        assertEquals(Document.Kind.FILE, after.kind)
        assertFalse(vault.resolve(note.path).exists())
        val notes = vault.resolve(after.notesPath!!).readText()
        val body = Frontmatter.parse(text)!!.body.trim()
        assertFalse(notes.contains(body.lines().first { it.isNotBlank() }), "the note's text is not in the notes file")
        assertEquals(note.meta.title, Frontmatter.parse(notes)!!.data["title"])
        assertEquals(text, String(Age.decrypt(vault.resolve(after.path).readBytes(), identity)))

        val undo = service.undo(encrypt)
        stage(undo.id, id)
        service.applyPlan(undo.id)
        val back = doc(id)
        assertEquals(Document.Kind.MARKDOWN, back.kind)
        assertEquals(note.path, back.path)
        assertEquals(
            Frontmatter.parse(text)!!.body.trim(),
            Frontmatter.parse(vault.resolve(back.path).readText())!!.body.trim(),
        )
        assertEquals(note.meta.raw - "sha256", back.meta.raw - "sha256")
        assertEquals(problems, scan().problems)
    }

    @Test
    fun `the same file coming in again is recognised by the hash chiro kept`() {
        turnOn()
        val id = id(letter)
        val hash = doc(id).meta.sha256!!
        apply(Encrypt(id))
        val snapshot = scan()
        assertEquals(id, snapshot.holding(hash)?.meta?.id)
        assertTrue(hash in snapshot.contentHashes)
    }

    @Test
    fun `the doctor names what is not encrypted yet, and what lost its settings`() {
        turnOn()

        fun check(): Doctor.Result = scan().let { Doctor(vault, it, Policies.of(it)).check() }
        // A problem, not a notice: it is what encryption was turned on against, and the daily check pushes it.
        val waiting = check().problems.filter { it.code == Problem.Code.NOT_ENCRYPTED }
        assertTrue(waiting.isNotEmpty())
        assertTrue(check().notices.none { it.code == Problem.Code.NOT_ENCRYPTED })
        assertTrue(
            check().problems.none {
                it.code == Problem.Code.ENCRYPTION_KEY ||
                    it.code == Problem.Code.ENCRYPTED_FILE
            },
        )

        val id = id(letter)
        apply(Encrypt(id))
        assertEquals(waiting.size - 1, check().problems.count { it.code == Problem.Code.NOT_ENCRYPTED })

        // The file replaced by something that is no age file.
        val file = vault.resolve(doc(id).path)
        val cipher = file.readBytes()
        file.writeBytes("plain again".toByteArray())
        assertTrue(check().problems.any { it.code == Problem.Code.ENCRYPTED_FILE })
        file.writeBytes(cipher)

        // The settings lost while a document is encrypted.
        val settings = vault.resolve("00-09 System/01 Chiro/${Encryption.FILE}")
        val yaml = settings.readText()
        settings.deleteExisting()
        assertTrue(check().problems.any { it.code == Problem.Code.ENCRYPTION_KEY })
        assertTrue(
            check().problems.none { it.code == Problem.Code.NOT_ENCRYPTED },
            "off: nothing waits to be encrypted",
        )
        settings.writeText(yaml.replace("recipient:", "recipient_:"))
        assertTrue(check().problems.any { it.code == Problem.Code.ENCRYPTION_KEY })
        assertNull(Encryption.of(scan()), "unreadable settings encrypt nothing")
    }

    @Test
    fun `a plan that decrypts and is rejected leaves no plain file behind`() {
        turnOn()
        val id = id(letter)
        apply(Encrypt(id))
        val plan = service.propose(listOf(Decrypt(id)), "user")
        stage(plan.id, id)
        val staged = vault.resolve(".chiro/decrypt").resolve(plan.id)
        assertTrue(Files.exists(staged))
        service.reject(plan.id)
        assertFalse(Files.exists(staged))
        assertNotNull(doc(id).meta.plainSha256)
    }
}
