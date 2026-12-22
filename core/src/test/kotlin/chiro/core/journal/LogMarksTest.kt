package chiro.core.journal

import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogMarksTest {
    private val dir: Path = createTempDirectory("chiro-marks")
    private val month = dir.resolve("2031-04.jsonl").also { it.writeText("{}\n") }
    private val marks = LogMarks()

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a month is skipped only for documents it was read not to hold`() {
        assertTrue(marks.mayHold(month, setOf("a")), "never read")
        marks.note(month, LogMarks.Stamp.of(month), setOf("a"))
        assertTrue(marks.mayHold(month, setOf("a", "b")))
        assertFalse(marks.mayHold(month, setOf("b")))
    }

    @Test
    fun `a month that changed, had an unreadable line or was cleared is read again`() {
        marks.note(month, LogMarks.Stamp.of(month), setOf("a"))
        month.appendText("{}\n")
        assertTrue(marks.mayHold(month, setOf("b")), "it changed")
        marks.note(month, null, setOf("a"))
        assertTrue(marks.mayHold(month, setOf("b")), "a line could not be read")
        marks.note(month, LogMarks.Stamp.of(month), setOf("a"))
        marks.clear()
        assertTrue(marks.mayHold(month, setOf("b")), "cleared")
    }
}
