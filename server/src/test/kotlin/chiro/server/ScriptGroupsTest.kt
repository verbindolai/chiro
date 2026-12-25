package chiro.server

import chiro.core.text.PdfScript
import chiro.core.text.ScriptTrigger
import chiro.server.web.SCRIPT_GROUPS
import chiro.server.web.scriptGroups
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The scripts of a PDF as the owner reads them. */
class ScriptGroupsTest {
    private val link = setOf(ScriptTrigger.LINK)

    @Test
    fun `scripts that differ only in numbers are one entry, and an odd one comes before them`() {
        val jumps = (1..286).map { PdfScript("this.pageNum = $it;", 6, link) }
        val odd = PdfScript("app.launchURL('https://example.org');", 1, link)
        val opening = PdfScript("this.pageNum = 1;", 9, setOf(ScriptTrigger.OPEN))
        val (groups, more) = scriptGroups(jumps + odd + opening)
        assertEquals(listOf(opening.text, odd.text, jumps[0].text), groups.map { it.text })
        assertTrue(groups[0].automatic)
        assertEquals(listOf("when you click a link"), groups[2].runs)
        assertEquals(286 * 6, groups[2].uses)
        assertEquals(jumps.drop(1).map { it.text }, groups[2].alike)
        assertEquals(0, more)
    }

    @Test
    fun `what is left out is counted`() {
        val words = (0 until SCRIPT_GROUPS + 7).map { "f" + "x".repeat(it) + "();" }
        val (groups, more) = scriptGroups(words.map { PdfScript(it, 1, link) })
        assertEquals(SCRIPT_GROUPS, groups.size)
        assertEquals(7, more)
    }
}
