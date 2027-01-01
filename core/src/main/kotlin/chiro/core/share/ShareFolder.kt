package chiro.core.share

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.outputStream

/**
 * The folder that chiro puts shared files into and the share service reads: one [SharedFile] for
 * each link, named after the link's id. It is all the service ever sees of chiro.
 */
class ShareFolder(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** A new link. chiro keeps the [id]; the [secret] is in the link alone. */
    class Link(
        val id: String,
        val secret: String,
        val expires: Instant,
    ) {
        /** What comes after the share service's public address. */
        val path: String get() = "/s/$id#$secret"
    }

    /** Puts an encrypted copy of [content] into the folder, for [lasts] and at most [MAX]. */
    fun add(
        manifest: SharedFile.Manifest,
        content: InputStream,
        lasts: Duration,
        password: String? = null,
    ): Link {
        require(lasts > Duration.ZERO && lasts <= MAX) { "a link lasts at most ${MAX.toHours()} hours" }
        require(password == null || password.isNotBlank()) { "the password is empty" }
        dir.createDirectories()
        val id = SharedFile.B64.encodeToString(SharedFile.random(16))
        val expires = clock.instant().plus(lasts)
        // The service never sees a half-written file: it knows only whole ids.
        val part = dir.resolve("$id$PART")
        try {
            val secret =
                part.outputStream().buffered().use {
                    SharedFile.seal(
                        manifest,
                        content,
                        expires,
                        password,
                        it,
                    )
                }
            Files.move(part, dir.resolve(id), StandardCopyOption.ATOMIC_MOVE)
            return Link(id, secret, expires)
        } finally {
            part.deleteIfExists()
        }
    }

    /** The file of the link [id] while it lasts; null for one that ended or never was. */
    fun live(id: String): Path? {
        if (!ID.matches(id)) return null
        val file = dir.resolve(id)
        val expires = SharedFile.header(file)?.expires ?: return null
        val left = Duration.ofSeconds(expires - clock.instant().epochSecond)
        // One that claims to last longer than any link may is not chiro's; a minute for clocks that differ.
        return file.takeIf { left > Duration.ZERO && left <= MAX + Duration.ofMinutes(1) }
    }

    /** Ends the link [id]; false when there was none. */
    fun end(id: String): Boolean = ID.matches(id) && dir.resolve(id).deleteIfExists()

    /** Deletes the files of ended links, and what an interrupted [add] left behind. */
    fun sweep() {
        if (!dir.isDirectory()) return
        val now = clock.instant()
        for (file in dir.listDirectoryEntries()) {
            if (ID.matches(file.name) && live(file.name) == null) {
                file.deleteIfExists()
            } else if (ID.matches(file.name.removeSuffix(PART)) && abandoned(file, now)) {
                file.deleteIfExists()
            }
        }
    }

    private fun abandoned(
        file: Path,
        now: Instant,
    ): Boolean =
        file.name.endsWith(PART) &&
            Files.getLastModifiedTime(file).toInstant().isBefore(now.minus(Duration.ofHours(1)))

    companion object {
        /** No link lasts longer. */
        val MAX: Duration = Duration.ofHours(24)

        /** 16 random bytes in base64url. */
        private val ID = Regex("[A-Za-z0-9_-]{22}")
        private const val PART = ".part"
    }
}
