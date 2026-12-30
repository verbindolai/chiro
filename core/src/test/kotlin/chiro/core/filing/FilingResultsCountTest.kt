package chiro.core.filing

import chiro.core.intake.Suggester
import chiro.core.journal.ArchiveTestRecord
import chiro.core.journal.FilingRecord
import chiro.core.journal.SourceResult
import chiro.core.journal.Tally
import chiro.core.service.VaultService
import java.nio.file.Path
import java.time.YearMonth
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the records add up to, and the test of chiro's own logic on the archive. */
class FilingResultsCountTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-count")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val results = vault.resolve("00-09 System/01 Chiro/results")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun said(
        folder: String?,
        right: Boolean?,
        within: String? = null,
        new: Boolean = false,
    ) = SourceResult(folder = folder, folderRight = right, categoryRight = right, within = within, newFolder = new)

    private fun record(
        doc: String,
        folder: String = "12.01",
        ts: String = "2026-12-05T10:00:00Z",
        builtin: SourceResult? = null,
        classifier: SourceResult? = null,
        rule: SourceResult? = null,
    ) = FilingRecord(
        ts = ts,
        doc = doc,
        folder = folder,
        existed = true,
        builtin = builtin,
        classifier = classifier,
        rule = rule,
    )

    private fun count(
        vararg records: FilingRecord,
        since: YearMonth? = null,
    ) = FilingResults(records.toList(), since, ZoneOffset.UTC)

    @Test
    fun `the classifier's folder has the last word, and each source counts by itself`() {
        val counted =
            count(
                record("a", builtin = said("12.01", true)),
                record("b", builtin = said("12.01", true), classifier = said("41.01", false)),
                record("c", builtin = said("41.01", false), classifier = said("12.01", true)),
                // A sealed area in which chiro found no folder: the inbox showed none.
                record("d", builtin = said("12.01", true), classifier = said(null, null, within = "40-49")),
                // It answered nothing chiro could use: chiro's own stayed.
                record("e", builtin = said("12.01", true), classifier = said(null, null)),
                record("f", builtin = said(null, null)),
                record("g"),
            )
        assertEquals(FilingResults.Month(filed = 6, right = 3, changed = 1, none = 2), counted.total)
        assertEquals(1, counted.unknown)
        assertEquals(Tally(4, 5), counted.sources.getValue(FilingResults.BUILTIN).folder)
        assertEquals(Tally(1, 2), counted.sources.getValue(FilingResults.CLASSIFIER).folder)
        assertEquals(listOf("41.01" to "12.01" to 1), counted.corrected)
    }

    @Test
    fun `a rule's folder is the one the inbox showed, whatever the others said`() {
        val counted =
            count(
                record(
                    "a",
                    builtin = said("41.01", false),
                    classifier = said("55.01", false),
                    rule = said("12.01", true),
                ),
                record(
                    "b",
                    builtin = said("12.01", true),
                    classifier = said("12.01", true),
                    rule = said("41.01", false),
                ),
                // It filled in other fields only: the folder was the classifier's.
                record("c", builtin = said("41.01", false), classifier = said("12.01", true), rule = said(null, null)),
            )
        val month = FilingResults.Month(filed = 3, right = 2, changed = 1)
        assertEquals(month, counted.total)
        assertEquals(listOf(month), counted.months.values.toList())
        // Not what the others got wrong, which the owner never saw.
        assertEquals(listOf("41.01" to "12.01" to 1), counted.corrected)
        assertEquals(Tally(1, 2), counted.sources.getValue(FilingResults.RULE).folder)
        assertEquals(Tally(1, 3), counted.sources.getValue(FilingResults.BUILTIN).folder)
    }

    @Test
    fun `a document counts once, in the month of its last filing`() {
        val counted =
            count(
                record("a", ts = "2026-11-30T10:00:00Z", builtin = said("41.01", false)),
                record("a", ts = "2026-12-01T10:00:00Z", builtin = said("12.01", true)),
                record("b", ts = "2026-10-01T10:00:00Z", builtin = said("12.01", true)),
            )
        assertEquals(listOf(YearMonth.of(2026, 12), YearMonth.of(2026, 10)), counted.months.keys.toList())
        assertEquals(FilingResults.Month(filed = 2, right = 2), counted.total)
        val late =
            count(
                record("b", ts = "2026-10-01T10:00:00Z", builtin = said("12.01", true)),
                since = YearMonth.of(2026, 11),
            )
        assertEquals(0, late.total.filed)
    }

    @Test
    fun `what was corrected most often comes first, and a new folder is no correction to learn from`() {
        val wrong = said("41.01", false)
        val counted =
            count(
                record("a", "55.01", builtin = said("12.01", false)),
                record("b", builtin = wrong),
                record("c", builtin = wrong),
                record("d", builtin = said("12.09", false, new = true)),
            )
        assertEquals(listOf("41.01" to "12.01" to 2, "12.01" to "55.01" to 1), counted.corrected)
    }

    @Test
    fun `the archive test tries each document as if it were new, and keeps totals only`() {
        val before = service.snapshot!!
        var last = 0 to 0
        val test = ArchiveTest(service).run { done, total -> last = done to total }
        assertTrue(test.documents > 0)
        assertEquals(test.documents - 1 to test.documents, last)
        assertEquals(Suggester.filed(before).size, test.documents + test.leftOut)
        assertTrue(test.right in 1..test.categoryRight && test.categoryRight <= test.documents)
        assertEquals(
            Tally(test.right, test.documents),
            test.logic.values.fold(Tally()) { a, b ->
                Tally(
                    a.right + b.right,
                    a.of + b.of,
                )
            },
        )
        // The same again: no try leaves anything behind for the next.
        assertEquals(test, ArchiveTest(service).run())
        assertEquals(emptyList(), service.pendingPlans())

        service.recordTest(test)
        val written = results.resolve("archive-tests.jsonl").readText().replace(Regex(""""ts":"[^"]*""""), "")
        val ids =
            Suggester
                .folders(
                    before,
                ).map { it.substringAfterLast('/') }
                .filter { it.matches(Regex("""\d\d\.\d\d .+""")) }
        assertTrue(ids.isNotEmpty())
        for (id in ids) {
            for (part in id.split(' ', limit = 2)) assertFalse(part in written, part)
        }
    }

    @Test
    fun `tests lie beside the records, belong to the vault, and go with them`() {
        val log = assertNotNull(service.results())
        log.append(listOf(record("01K0000000000000000000TEST", builtin = said("12.01", true))))
        service.recordTest(ArchiveTestRecord(version = "1.0", documents = 3, right = 2, categoryRight = 3, leftOut = 1))
        assertEquals(1, log.read().size)
        assertEquals(listOf(2), log.tests().map { it.right })
        service.sync(full = true)
        val paths = results.listDirectoryEntries().map { vault.relativize(it).toString() }
        assertEquals(2, paths.size)
        assertTrue(service.snapshot!!.systemFiles.containsAll(paths))
        assertTrue(service.snapshot!!.problems.none { it.path in paths })

        service.deleteResults()
        assertEquals(emptyList(), results.listDirectoryEntries().map { it.name })
        assertEquals(0, log.read().size + log.tests().size)
        assertTrue(results.exists())
        // Nothing there yet, or any more: nothing to delete.
        service.deleteResults()
    }
}
