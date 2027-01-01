package chiro.core.share

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShareFolderTest {
    private class Time(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private val time = Time(Instant.parse("2027-01-01T10:00:00Z"))
    private val dir = Files.createTempDirectory("share").resolve("share")
    private val folder = ShareFolder(dir, time)
    private val manifest = SharedFile.Manifest("Invoice from the plumber", "invoice.pdf", "application/pdf")
    private val content = "what the document says".toByteArray()

    private fun add(
        lasts: Duration = Duration.ofHours(6),
        password: String? = null,
    ) = folder.add(manifest, content.inputStream(), lasts, password)

    @Test
    fun `a link lasts as long as it was given and no longer`() {
        val link = add()
        assertNotNull(folder.live(link.id))
        time.now += Duration.ofHours(6) - Duration.ofSeconds(1)
        assertNotNull(folder.live(link.id))
        time.now += Duration.ofSeconds(1)
        assertNull(folder.live(link.id))
    }

    @Test
    fun `no link lasts more than a day`() {
        assertNotNull(folder.live(add(Duration.ofHours(24)).id))
        for (lasts in listOf(Duration.ofHours(24).plusSeconds(1), Duration.ZERO, Duration.ofHours(-1))) {
            assertFailsWith<IllegalArgumentException> { add(lasts) }
        }
        assertEquals(1, dir.listDirectoryEntries().size)
    }

    @Test
    fun `a file that claims to last longer is not handed out`() {
        val link = add(Duration.ofHours(24))
        time.now -= Duration.ofDays(2)
        assertNull(folder.live(link.id))
    }

    @Test
    fun `the file tells neither the title nor the content nor the secret`() {
        val link = add(password = "open sesame")
        val bytes = dir.resolve(link.id).readBytes().toString(Charsets.ISO_8859_1)
        for (hidden in listOf("Invoice", "invoice.pdf", "what the document says", link.secret, "sesame")) {
            assertFalse(hidden in bytes, hidden)
        }
        assertEquals("/s/${link.id}#${link.secret}", link.path)
    }

    @Test
    fun `every link has its own id and secret`() {
        val a = add()
        val b = add()
        assertNotEquals(a.id, b.id)
        assertNotEquals(a.secret, b.secret)
    }

    @Test
    fun `an id cannot name another file`() {
        add()
        dir.parent.resolve("outside").writeText("secret")
        Files.createSymbolicLink(dir.resolve("A".repeat(22)), dir.parent.resolve("outside"))
        for (id in listOf("", "..", "../outside", "%2e%2e/outside", "A".repeat(22), "A".repeat(23))) {
            assertNull(folder.live(id), id)
        }
        assertFalse(folder.end("../outside"))
        assertTrue(dir.parent.resolve("outside").exists())
    }

    @Test
    fun `a file that is not a shared file is no link`() {
        add()
        val id = "B".repeat(22)
        val magic = "CHIROSH1".toByteArray()
        for (bytes in listOf(
            ByteArray(0),
            "CHIRO".toByteArray(),
            magic,
            magic + byteArrayOf(127, 0, 0, 0),
            magic + byteArrayOf(0, 0, 0, 2) + "{}".toByteArray(),
            magic + byteArrayOf(0, 0, 0, 9) + "{".toByteArray(),
        )) {
            dir.resolve(id).writeBytes(bytes)
            assertNull(folder.live(id))
        }
    }

    @Test
    fun `an ended link is gone at once`() {
        val link = add()
        assertTrue(folder.end(link.id))
        assertNull(folder.live(link.id))
        assertFalse(folder.end(link.id))
    }

    @Test
    fun `sweeping deletes ended links and broken writes and nothing else`() {
        val short = add(Duration.ofHours(1))
        val long = add(Duration.ofHours(24))
        dir.resolve("notes.txt").writeText("someone's own")
        val old = dir.resolve("C".repeat(22) + ".part").also { it.writeText("half") }
        Files.setLastModifiedTime(old, FileTime.from(time.now))
        val fresh = dir.resolve("D".repeat(22) + ".part").also { it.writeText("half") }
        time.now += Duration.ofHours(2)
        Files.setLastModifiedTime(fresh, FileTime.from(time.now))

        folder.sweep()

        assertFalse(dir.resolve(short.id).exists())
        assertEquals(setOf(long.id, "notes.txt", fresh.name), dir.listDirectoryEntries().map { it.name }.toSet())
    }

    @Test
    fun `a write that fails leaves nothing behind`() {
        val broken =
            object : java.io.InputStream() {
                override fun read(): Int = throw java.io.IOException("the disk is gone")
            }
        assertFailsWith<java.io.IOException> { folder.add(manifest, broken, Duration.ofHours(1)) }
        assertEquals(emptyList(), dir.listDirectoryEntries())
    }

    /**
     * The file that web/test/share.test.ts opens with the recipient's code. When the format
     * changes on purpose, old files cannot be opened any more: that takes a new magic number.
     */
    @Test
    fun `the format is the one the browser's code is tested with`() {
        val seed =
            SharedFile.Seed(
                secret = ByteArray(32) { it.toByte() },
                salt = ByteArray(16) { (it + 100).toByte() },
                nonce = ByteArray(12) { (it + 200).toByte() },
            )
        val title = SharedFile.Manifest("Rechnung über 12 €", "rechnung.txt", "text/plain")
        for ((name, password) in listOf("plain" to null, "password" to "Grüße 1")) {
            val out = ByteArrayOutputStream()
            val secret =
                SharedFile.seal(
                    title,
                    content.inputStream(),
                    Instant.ofEpochSecond(1_800_000_000),
                    password,
                    out,
                    seed,
                )
            assertEquals("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", secret)
            val expected = javaClass.getResource("/share/$name.b64")?.readText()?.trim()
            assertEquals(expected, Base64.getEncoder().encodeToString(out.toByteArray()), name)
        }
    }
}
