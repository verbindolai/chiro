package chiro.core.intake

import chiro.core.classify.ClassifierClient
import chiro.core.classify.ClassifierModel
import chiro.core.classify.CloudClassifier
import chiro.core.classify.ModelReply
import chiro.core.clients.ClientRegistry
import chiro.core.filing.Condition
import chiro.core.filing.FilingRule
import chiro.core.filing.FilingRules
import chiro.core.filing.Where
import chiro.core.gateway.Gateway
import chiro.core.journal.FilingRecord
import chiro.core.mirror.MirrorSelection
import chiro.core.policy.Policies
import chiro.core.service.VaultService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What filing from the inbox notes about the suggestions, and what it never does. */
class FilingResultsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-results")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val results = vault.resolve("00-09 System/01 Chiro/results")
    private val kept = vault.resolve(".chiro/suggestions")
    private val finance = "10-19 Finanzen/12 Rechnungen & Belege"

    /** Files everything in 12.01 as an invoice. */
    private val classifier =
        CloudClassifier(
            ClassifierClient("01JZZZZZZZZZZZZZZZZZZZZZZZ", "Cloud classifier", active = true),
            ClassifierModel { _, _, _ ->
                val answer =
                    buildJsonObject {
                        put("n", 1)
                        put("id", "12.01")
                        put("type", "invoice")
                    }
                ModelReply.of(buildJsonObject { put("answers", buildJsonArray { add(answer) }) })
            },
            service.audit(),
        )

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun capture(
        text: String = "Zirbenkogel Bergbahn\n\nJahreskarte für Quendolin Rabenalt",
        name: String = "Zirbenkarte.txt",
        with: CloudClassifier? = null,
    ): String {
        val capture = Capture(service, temp.resolve("staging"), classifier = { with })
        return capture
            .staged { staging ->
                staging.resolve(name).writeText(text)
                capture.take(staging, name)
            }.id!!
    }

    private fun file(
        id: String,
        folder: String,
        title: String = "Jahreskarte",
        type: String? = null,
        create: Boolean = false,
    ): String {
        val filing = Filing(folder, title, LocalDate.parse("2026-02-03"), "Zirbenkogel", type, createFolder = create)
        return Inbox(service).file(id, filing).id.also { service.apply(it) }
    }

    private fun records(): List<FilingRecord> = service.results()!!.read()

    @Test
    fun `chiro's own pick and the classifier's are each compared with what the owner chose`() {
        val id = capture(with = classifier)
        val own = assertNotNull(service.suggestions.get(id)).builtin
        file(id, "$finance/12.01 Voltwerk Elektronik", type = "invoice")

        val record = records().single()
        assertEquals(id, record.doc)
        assertEquals("12.01", record.folder)
        assertTrue(record.existed)
        assertEquals(true, record.text)
        val said = assertNotNull(record.classifier)
        assertEquals("12.01", said.folder)
        assertEquals(true, said.folderRight)
        assertEquals(true, said.categoryRight)
        assertEquals(true, said.typeRight)
        assertNull(said.titleRight)
        assertNotNull(said.model)
        val mine = assertNotNull(record.builtin)
        assertEquals(own.folder?.substringAfterLast('/')?.substringBefore(' '), mine.folder)
        assertEquals(own.logic?.id, mine.logic)
        assertEquals(own.folder?.let { it == "$finance/12.01 Voltwerk Elektronik" }, mine.folderRight)
    }

    @Test
    fun `the owner's rules are a source of their own, and chiro's own pick stays chiro's`() {
        val rule =
            FilingRule(
                "Quendolins Bergbahn",
                listOf(Condition(Where.HEAD, listOf("Zirbenkogel"))),
                folder = "12.01",
                type = "invoice",
                tags = listOf("ausflug"),
            )
        vault.resolve("00-09 System/01 Chiro/filing.yaml").writeText(FilingRules.write(listOf(rule)))
        service.sync()
        val first = capture(with = classifier)
        val second = capture("Zirbenkogel Bergbahn\n\nTageskarte", "Tageskarte.txt", with = classifier)
        val own = assertNotNull(service.suggestions.get(first)).builtin
        assertNotEquals("$finance/12.01 Voltwerk Elektronik", own.folder)
        file(first, "$finance/12.01 Voltwerk Elektronik", type = "invoice")
        file(second, "$finance/12.77 Zirbenkogel", type = "letter", create = true)

        val (right, wrong) = records().map { assertNotNull(it.rule) }
        assertEquals(listOf<Any?>("12.01", true, true), listOf(right.folder, right.folderRight, right.typeRight))
        assertEquals(listOf<Any?>("12.01", false, false), listOf(wrong.folder, wrong.folderRight, wrong.typeRight))
        // The rule left the correspondent to chiro; its tag was not kept.
        assertNull(right.correspondentRight)
        assertEquals(false, right.tagsRight)
        assertNotEquals("12.01", records().first().builtin?.folder)
        val written = results.listDirectoryEntries().single().readText()
        for (word in listOf("Quendolin", "Bergbahn", "ausflug")) assertFalse(word in written, "$word is in $written")

        vault.resolve("00-09 System/01 Chiro/filing.yaml").writeText(FilingRules.write(emptyList()))
        service.sync()
        file(capture("Zirbenkogel Bergbahn\n\nParkschein", "Parkschein.txt"), "$finance/12.01 Voltwerk Elektronik")
        assertNull(records().last().rule)
    }

    @Test
    fun `a record holds numbers and no word of the document, its folder or its sender`() {
        val id = capture(with = classifier)
        file(id, "$finance/12.77 Zirbenkogel", title = "Jahreskarte Rabenalt", create = true)
        val written = results.listDirectoryEntries().single().readText()
        for (word in listOf(
            "Zirben",
            "Rabenalt",
            "Quendolin",
            "Jahreskarte",
            "Voltwerk",
            "Finanzen",
            "Rechnungen",
            ".txt",
        )) {
            assertFalse(word in written, "$word is in $written")
        }
        assertEquals("12.77", records().single().folder)
        assertFalse(records().single().existed)
    }

    @Test
    fun `what a notes file says of its source cannot bring words into a record`() {
        val id = capture()
        val notes = vault.resolve(service.snapshot!!.document(id)!!.notesPath!!)
        notes.writeText(notes.readText().replace(Regex("(?m)^source: .*$"), "source: Quendolin Rabenalt"))
        service.sync()
        file(id, "$finance/12.01 Voltwerk Elektronik")
        assertEquals("other", records().single().source)
        assertFalse("Rabenalt" in results.listDirectoryEntries().single().readText())
    }

    @Test
    fun `accept all writes one record a document, and one that stays in the inbox writes none`() {
        val before =
            service.snapshot!!.documents.count { it.meta.status == "inbox" }
        val plan = assertNotNull(Inbox(service).acceptAll())
        assertEquals(emptyList(), records())
        service.apply(plan.id)
        val left = service.snapshot!!.documents.count { it.meta.status == "inbox" }
        assertEquals(before - left, records().size)
        assertTrue(records().isNotEmpty())
    }

    @Test
    fun `a folder made after the suggestion was not there for it`() {
        val first = capture()
        val second = capture("Zirbenkogel Bergbahn\n\nParkschein", "Parkschein.txt")
        val folder = "$finance/12.77 Zirbenkogel"
        file(first, folder, create = true)
        file(second, folder)
        assertEquals(listOf(false, false), records().map { it.existed })
        val third = capture("Zirbenkogel Bergbahn\n\nTageskarte", "Tageskarte.txt")
        file(third, folder)
        assertTrue(records().last().existed)
    }

    @Test
    fun `filed again after an undo, a document is compared again`() {
        val id = capture(with = classifier)
        val plan = file(id, "$finance/12.01 Voltwerk Elektronik")
        service.apply(service.undo(plan).id)
        file(id, "$finance/12.77 Zirbenkogel", create = true)
        assertEquals(listOf(true, false), records().map { it.classifier?.folderRight })
    }

    @Test
    fun `a filing goes through when nothing can be recorded`() {
        val id = capture()
        results.writeText("in the way")
        Files.walk(kept).use { files -> files.filter { Files.isRegularFile(it) }.forEach { it.writeText("{") } }
        file(id, "$finance/12.01 Voltwerk Elektronik")
        assertNull(
            service.snapshot!!
                .document(id)!!
                .meta.status,
        )
    }

    @Test
    fun `no client, chat or mirror gets the results`() {
        val id = capture()
        file(id, "$finance/12.01 Voltwerk Elektronik")
        service.sync(full = true)
        val log = results.listDirectoryEntries().single()
        val path = vault.relativize(log).toString()
        val snapshot = service.snapshot!!
        assertTrue(path in snapshot.systemFiles)
        assertTrue(snapshot.problems.none { it.path == path })
        assertTrue(snapshot.documents.none { "/results/" in it.path })

        val gateway = Gateway(service)
        val folder = path.substringBeforeLast('/')
        val calls =
            listOf(
                Gateway.SEARCH to """{"query":"folder_right"}""",
                Gateway.BROWSE to """{"path":"$folder"}""",
                Gateway.BROWSE to """{"path":"${folder.substringBeforeLast('/')}"}""",
                Gateway.RECENT to "{}",
                Gateway.GET_METADATA to """{"id":"$path"}""",
                Gateway.GET_DOCUMENT to """{"id":"$path"}""",
                Gateway.PLAN_CHANGES to """{"operations":[{"op":"move","id":"$path","to":"$finance"}]}""",
            )
        for (client in ClientRegistry.of(snapshot).clients) {
            for ((tool, args) in calls) {
                val answer = gateway.call(client, tool, Json.parseToJsonElement(args).jsonObject).toString()
                assertFalse("folder_right\"" in answer && "builtin" in answer, "$tool gave ${client.name} the results")
                assertFalse(log.fileName.toString() in answer && "error" !in answer.lowercase(), "$tool named the file")
            }
        }
        val policies = Policies.of(snapshot)!!
        val widest = MirrorSelection(policies.tiers.last().id, listOf("00-09", "10-19"))
        assertTrue(widest.device(snapshot, policies).documents.none { it.path.startsWith("00-09 System/01") })
    }

    @Test
    fun `the kept suggestions of encrypted documents and of old filings go`() {
        val ids = (1..3).map { capture(name = "Karte-$it.txt", text = "Karte Nummer $it") }
        val now = Instant.now()
        service.suggestions.prune(setOf(ids[0]), setOf(ids[1]), now)
        assertEquals(listOf(true, false, true), ids.map { kept.resolve("$it.json").exists() })
        service.suggestions.prune(setOf(ids[0]), emptySet(), now + Duration.ofDays(31))
        assertEquals(listOf(true, false, false), ids.map { kept.resolve("$it.json").exists() })
    }
}
