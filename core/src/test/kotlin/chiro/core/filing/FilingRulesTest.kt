package chiro.core.filing

import chiro.core.classify.ClassifierClient
import chiro.core.classify.ClassifierModel
import chiro.core.classify.CloudClassifier
import chiro.core.classify.ModelReply
import chiro.core.intake.Capture
import chiro.core.intake.FilingSuggestion
import chiro.core.intake.Importer
import chiro.core.intake.Inbox
import chiro.core.intake.ReviewWorker
import chiro.core.intake.SuggestedFields
import chiro.core.intake.Suggester
import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.service.Doctor
import chiro.core.service.VaultService
import chiro.core.vault.Problem
import chiro.core.vault.SchemaCheck
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilingRulesTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-filing")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val file = vault.resolve("00-09 System/01 Chiro/filing.yaml")
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val sent = mutableListOf<String>()

    /** A model that puts every document into 12.01 as an invoice of Musterwerk. */
    private val classifier =
        CloudClassifier(
            ClassifierClient(CLASSIFIER, "Cloud classifier", active = true),
            ClassifierModel { _, user, _ ->
                sent += user
                ModelReply.of(
                    buildJsonObject {
                        put(
                            "answers",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("n", 1)
                                        put("id", "12.01")
                                        put("type", "invoice")
                                        put("correspondent", "Musterwerk")
                                    },
                                )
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

    private val folders = Suggester.folders(service.snapshot!!)
    private val open = assertNotNull(FilingRules.folderOf("12.01", folders))
    private val energy = folders.first { it.startsWith("50-59") && Regex("""/\d\d\.\d\d """) in it }
    private val sealed = folders.first { it.startsWith("40-49") && Regex("""/\d\d\.\d\d """) in it }

    private fun number(folder: String) = folder.substringAfterLast('/').substringBefore(' ')

    private fun rule(
        name: String,
        vararg words: String,
        where: Where = Where.HEAD,
        folder: String? = null,
        type: String? = null,
        correspondent: String? = null,
        tags: List<String> = emptyList(),
        unless: List<Condition> = emptyList(),
    ) = FilingRule(name, listOf(Condition(where, words.toList())), unless, folder, type, correspondent, tags)

    private fun looks(
        text: String,
        name: String = "scan.pdf",
        source: String? = "upload",
    ) = Looks(name, text, source)

    private fun save(vararg rules: FilingRule) {
        file.writeText(FilingRules.write(rules.toList()))
        service.sync()
    }

    private var taken = 0

    /** Takes a text file into the inbox and lets the classifier review it. */
    private fun take(
        text: String,
        fields: SuggestedFields? = null,
    ): FilingSuggestion =
        ReviewWorker(service, { classifier }, gather = Duration.ofHours(1)).use { worker ->
            val name = "Notiz-${++taken}.txt"
            val id =
                Capture(service, temp.resolve("staging"), later = worker).run {
                    staged { staging ->
                        Files.writeString(staging.resolve(name), text)
                        val origin = fields?.let { "client:01K0000000000000000000TEST" }
                        take(staging, name, "chiro", origin, Importer.Given(fields = fields))
                    }.id!!
                }
            worker.pass()
            Inbox.suggestion(assertNotNull(service.snapshot!!.document(id)).meta)
        }

    @Test
    fun `words are found whole, in any case and spacing, and only where the condition looks`() {
        val filler = (1..12).joinToString("\n") { "Zeile $it" }
        val head = rule("a", "Allbund Kasse", type = "letter")
        assertTrue(head.fits(looks("ALLBUND\u00a0KASSE\nPostfach 1")))
        assertTrue(head.fits(looks("", name = "allbund kasse 7.pdf")))
        assertFalse(head.fits(looks("Allbund Kassenbuch")))
        assertFalse(head.fits(looks("$filler\nAllbund Kasse")))
        assertTrue(
            rule("b", "Allbund Kasse", where = Where.TEXT, type = "letter").fits(looks("$filler\nAllbund Kasse")),
        )
        // An umlaut written as two characters is the same word.
        assertTrue(rule("c", "Müller", type = "letter").fits(looks("Mu\u0308ller GmbH")))
        val mine = rule("d", "you", where = Where.ADDED_BY, type = "letter")
        assertTrue(mine.fits(looks("x")))
        assertFalse(mine.fits(looks("x", source = "client:abc")))
        assertTrue(
            rule(
                "e",
                "mirror:laptop",
                where = Where.ADDED_BY,
                type = "letter",
            ).fits(looks("x", source = "mirror:laptop")),
        )
    }

    @Test
    fun `any word is enough, every condition has to fit, and an exception rules it out`() {
        val rule =
            FilingRule(
                "a",
                listOf(Condition(Where.HEAD, listOf("Allbund", "Nordkasse")), Condition(Where.TEXT, listOf("Beitrag"))),
                listOf(Condition(Where.TEXT, listOf("Mahnung"))),
                type = "letter",
            )
        assertTrue(rule.fits(looks("Nordkasse\nIhr Beitrag")))
        assertFalse(rule.fits(looks("Nordkasse\nIhr Vertrag")))
        assertFalse(rule.fits(looks("Nordkasse\nIhr Beitrag, Mahnung")))
    }

    @Test
    fun `the first rule decides a field, tags add up, and the rest stays chiro's`() {
        val own =
            FilingSuggestion(
                folder = open,
                newFolder = false,
                correspondent = null,
                confidence = 0.5,
                type = "invoice",
                title = "Beleg",
                date = LocalDate.of(2026, 3, 4),
                tags = listOf("alt"),
            )
        val rules =
            FilingRules(
                listOf(
                    rule("eins", "Allbund", type = "letter", tags = listOf("steuer/{year}")),
                    rule("zwei", "Allbund", folder = number(energy), type = "contract", tags = listOf("wohnen")),
                ),
            )
        val ruled = rules.apply(own, looks("Allbund"), folders)
        val s = ruled.suggestion
        assertEquals(energy, s.folder)
        assertEquals("letter", s.type)
        assertEquals("Beleg", s.title)
        assertEquals(listOf("steuer/2026", "wohnen", "alt"), s.tags)
        assertEquals(mapOf("path" to "zwei", "type" to "eins", "tags" to "eins, zwei"), s.byRule)
        assertEquals(SuggestedFields(type = "invoice", folder = open), s.rules)
        assertFalse(ruled.staysLocal)
        assertEquals(own, rules.apply(own, looks("Nordkasse"), folders).suggestion)
        // A year chiro does not know is not made up.
        val undated = rules.apply(own.copy(date = null), looks("Allbund"), folders).suggestion
        assertEquals(listOf("wohnen", "alt"), undated.tags)
    }

    @Test
    fun `what is written reads back the same and passes the schema`() {
        val rules =
            listOf(
                rule(
                    "Strom: \"Haus\"",
                    "41.10",
                    "ja",
                    "# x",
                    folder = "41.10",
                    correspondent = "null",
                    tags = listOf("a/b"),
                ).copy(id = "01K0000000000000000000RULE"),
                rule(
                    "b",
                    "you",
                    where = Where.ADDED_BY,
                    type = "letter",
                    unless = listOf(Condition(Where.TEXT, listOf("nein"))),
                ),
            )
        val text = FilingRules.write(rules)
        assertEquals(rules, FilingRules.parse(text).rules)
        val data = Load(LoadSettings.builder().build()).loadFromString(text)
        assertEquals(emptyList(), SchemaCheck().check(SchemaCheck.Schema.FILING, data))
        // Written by hand, without quotes: the last zero is there again.
        val byHand = "chiro: 0\nrules:\n- name: a\n  when: [{in: head, any: Allbund}]\n  set: {folder: 41.10}\n"
        assertEquals(
            "41.10",
            FilingRules
                .parse(byHand)
                .rules
                .single()
                .folder,
        )
        assertFailsWith<IllegalArgumentException> { FilingRules.parse("chiro: 0\nrules:\n- name: a\n") }
    }

    @Test
    fun `the classifier and a client fill in only what the rules leave open`() {
        save(rule("Flussbau letters", "Flussbau", folder = number(energy), type = "letter"))
        val s = take("Flussbau\nEin kurzer Satz von Musterwerk.")
        assertEquals(1, sent.size)
        assertEquals(energy, s.folder)
        assertEquals("letter", s.type)
        assertEquals("Musterwerk", s.correspondent)
        assertEquals("invoice", s.classifier?.type)
        assertEquals(mapOf("path" to "Flussbau letters", "type" to "Flussbau letters"), s.byRule)

        val given = SuggestedFields(folder = open, type = "invoice", correspondent = "Beispiel AG")
        val client = take("Flussbau\nEin zweiter Satz.", given)
        assertEquals(energy, client.folder)
        assertEquals("letter", client.type)
        assertEquals("Beispiel AG", client.correspondent)
        assertEquals(open, client.client?.folder)
    }

    @Test
    fun `what is kept as chiro's own suggestion is without the rules`() {
        save(rule("Wohnen", "Allbund", folder = number(energy), type = "contract", correspondent = "Beispiel AG"))
        val text = "Allbund\nEin kurzer Satz."
        val suggester = Suggester(folders, service.examples.of(service.snapshot!!))
        val inbox =
            vault
                .resolve(
                    service.snapshot!!
                        .documents
                        .first { it.meta.status == "inbox" }
                        .path,
                ).parent
        // Uploaded, and found in the inbox by intake.
        take(text)
        Files.writeString(inbox.resolve("Fund.txt"), text)
        service.sync()
        Inbox(service).intake()

        for (name in listOf("Notiz-1.txt", "Fund.txt")) {
            val document = service.snapshot!!.documents.single { it.fileName.endsWith(name) }
            assertEquals(energy, Inbox.suggestion(document.meta).folder)
            val own = suggester.suggest(text, name)
            val kept = assertNotNull(service.suggestions.get(document.meta.id!!)).builtin
            assertContains(assertNotNull(kept.folder), "40-49 Gesundheit")
            assertEquals(
                listOf(own.folder, own.type, own.correspondent),
                listOf(kept.folder, kept.type, kept.correspondent),
            )
        }
    }

    @Test
    fun `what chiro itself would seal stays here though a rule puts it elsewhere`() {
        save(rule("Wohnen", "Allbund", folder = number(energy)))
        val s = take("Allbund\nEin kurzer Satz.")
        assertEquals(energy, s.folder)
        assertContains(assertNotNull(s.rules?.folder), "40-49 Gesundheit")
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `a rule into a sealed folder, one whose folder is gone and a broken file keep the document here`() {
        save(rule("Praxis", "Allbund", folder = number(sealed)))
        assertEquals(sealed, take("Allbund\nEin kurzer Satz.").folder)
        assertEquals(emptyList(), sent)

        save(rule("Weg", "Allbund", folder = "12.98"))
        assertNull(take("Allbund\nEin anderer Satz.").byRule["path"])
        assertEquals(emptyList(), sent)
        take("Nordkasse\nEin Satz, den keine Regel trifft.")
        assertEquals(1, sent.size)

        file.writeText("rules: [")
        service.sync()
        take("Nordkasse\nNoch ein Satz.")
        assertEquals(1, sent.size)
    }

    @Test
    fun `a renamed folder is still the rule's`() {
        save(rule("Strom", "Allbund", folder = number(energy)))
        val renamed = energy.substringBeforeLast('/') + "/" + number(energy) + " Neuer Name"
        Files.move(vault.resolve(energy), vault.resolve(renamed))
        service.sync()
        assertEquals(renamed, take("Allbund\nEin kurzer Satz.").folder)
    }

    @Test
    fun `doctor names a rule without its folder and a file it cannot use, never the rule's name`() {
        fun found() =
            Doctor(vault, service.snapshot!!, Policies.of(service.snapshot!!), pdfs = false)
                .check()
                .problems
                .filter { it.code == Problem.Code.FILING_RULE }
        save(rule("Strom", "Allbund", folder = number(energy)))
        assertEquals(emptyList(), found())
        assertEquals(
            JournalEvent.FILING_CHANGED,
            service
                .journal()!!
                .read()
                .last()
                .type,
        )
        save(rule("Geheim", "Allbund", folder = "12.98"))
        assertContains(found().single().message, "filing rule 1 names folder 12.98")
        assertFalse("Geheim" in found().single().message)
        file.writeText("rules: [")
        service.sync()
        assertContains(found().single().message, "cannot use")
    }

    @Test
    fun `the preview finds filed documents and says how many it knows by title only`() {
        val snapshot = service.snapshot!!
        val filed = Suggester.filed(snapshot).first { it.meta.correspondent != null }
        val rule = rule("a", filed.meta.correspondent!!, type = "letter")
        val result = FilingPreview(service).of(rule, snapshot)
        assertContains(result.fits.map { it.meta.id }, filed.meta.id)
        val mine = rule("b", "client:none", where = Where.ADDED_BY, type = "letter")
        assertEquals(FilingPreview.Result(emptyList(), 0), FilingPreview(service).of(mine, snapshot))
    }

    private companion object {
        const val CLASSIFIER = "01K00000000000000000CLASS1"
    }
}
