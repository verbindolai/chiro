package chiro.core.filing

import chiro.core.journal.Tally
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keeps chiro's own filing logic as good as it is, on the sample vault's invented documents. */
class ArchiveTestTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")

    @Test
    fun `chiro's own logic finds as many folders of the sample vault as before`() {
        val totals = ArchiveTest(sample).run()
        println("Suggestions on the sample vault: $totals")
        // Raise the floors when the logic gets better; lower them only for a reason worth writing down.
        assertTrue(totals.folder.right >= FOLDERS, "right folders: ${totals.folder}, at least $FOLDERS before")
        assertTrue(
            totals.category.right >= CATEGORIES,
            "right categories: ${totals.category}, at least $CATEGORIES before",
        )
        // Fewer tried would make the floors mean less.
        assertTrue(totals.folder.of >= TRIED, "only ${totals.folder.of} tried, at least $TRIED before")
    }

    @Test
    fun `the totals add up, and one try leaves nothing behind for the next`() {
        val totals = ArchiveTest(sample).run()
        assertEquals(totals.folder.of, totals.category.of)
        assertTrue(totals.folder.right <= totals.category.right)
        val steps = totals.steps.values
        assertEquals(totals.folder, Tally(steps.sumOf { it.right }, steps.sumOf { it.of }))
        assertEquals(totals, ArchiveTest(sample).run())
    }

    private companion object {
        const val FOLDERS = 21
        const val CATEGORIES = 22
        const val TRIED = 26
    }
}
