package chiro.server

import chiro.core.text.PdfInspection
import chiro.server.web.PdfChecks
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PdfChecksTest {
    private val file = Path.of("book.pdf")

    @Test
    fun `a slow check leaves the thread that asked free`() =
        runBlocking {
            val go = CountDownLatch(1)
            val checks =
                PdfChecks {
                    go.await()
                    PdfInspection("text")
                }
            val slow = async { checks.of(file, "a") }
            // The same single thread goes on while the check waits; were it blocked, this would never run.
            withTimeout(10_000) { async { go.countDown() }.await() }
            assertEquals("", slow.await()?.text)
        }

    @Test
    fun `one check runs at a time, and the same bytes are read once`() =
        runBlocking {
            val running = AtomicInteger()
            val most = AtomicInteger()
            val runs = AtomicInteger()
            val checks =
                PdfChecks {
                    most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                    runs.incrementAndGet()
                    Thread.sleep(50)
                    running.decrementAndGet()
                    PdfInspection("text", javascript = 1)
                }
            val all = listOf("a", "b", "a", "c", "b").map { async { checks.of(file, it) } }.awaitAll()
            assertEquals(List(5) { 1 }, all.map { it?.javascript })
            assertEquals(1, most.get())
            assertEquals(3, runs.get())
        }

    @Test
    fun `an unreadable file is remembered, bytes without a checksum are read each time`() =
        runBlocking {
            val runs = AtomicInteger()
            val checks =
                PdfChecks {
                    runs.incrementAndGet()
                    null
                }
            repeat(2) { assertNull(checks.of(file, "a")) }
            assertEquals(1, runs.get())
            repeat(2) { assertNull(checks.of(file, null)) }
            assertEquals(3, runs.get())
        }
}
