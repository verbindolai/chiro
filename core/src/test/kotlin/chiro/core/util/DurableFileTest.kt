package chiro.core.util

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

class DurableFileTest {
    private val dir: Path = createTempDirectory("chiro-durable")
    private val file = dir.resolve("2031-04.jsonl")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun names() = dir.listDirectoryEntries().map { it.name }.sorted()

    @Test
    fun `a file is replaced whole and nothing is left beside it`() {
        DurableFile.replace(file, "eins\n")
        DurableFile.replace(file, "zwei, länger\n")
        assertEquals("zwei, länger\n", file.readText())
        assertEquals(listOf(file.name), names())
    }

    @Test
    fun `a replacement that fails leaves the file as it was`() {
        file.writeText("eins\n")
        // The temporary name is taken by a folder that is not empty: it cannot be written.
        val temp = dir.resolve("taken").also { it.resolve("in").createDirectories() }
        assertFails { DurableFile.replace(file, "zwei\n", temp) }
        assertEquals("eins\n", file.readText())
    }

    @Test
    fun `a new file is written, and one that exists is never written over`() {
        DurableFile.create(file, "eins\n")
        DurableFile.settle(file)
        assertFailsWith<FileAlreadyExistsException> { DurableFile.create(file, "zwei\n") }
        assertEquals("eins\n", file.readText())
    }
}
