package chiro.core.util

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.name

/**
 * Replaces a file so that a power cut leaves the old file or the new one, whole. The new content
 * is written under another name and forced to the disk before it takes the file's name: a file
 * system that puts the rename on the disk before the data (XFS, ZFS, ext4 with delayed
 * allocation) otherwise comes back with an empty or cut-off file under the name.
 */
object DurableFile {
    /** [file] gets [text], by way of [temp] in the same folder. */
    fun replace(
        file: Path,
        text: String,
        temp: Path = file.resolveSibling(".${file.name}.tmp"),
    ) = replace(file, text.toByteArray(), temp)

    /** [file] gets [bytes], by way of [temp] in the same folder. */
    fun replace(
        file: Path,
        bytes: ByteArray,
        temp: Path = file.resolveSibling(".${file.name}.tmp"),
    ) {
        try {
            val options =
                arrayOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
            FileChannel.open(temp, *options).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(temp) }
            throw e
        }
        // Without this a power cut may bring the old file back, whole: never half of either.
        settleFolder(file)
    }

    /**
     * Writes [text] to [file], which must not exist, and returns once file and name are on the
     * disk: for a file that something else is deleted for.
     */
    fun create(
        file: Path,
        text: String,
    ) {
        FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(text.toByteArray())
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        settleFolder(file)
    }

    /** Forces [file], written earlier or moved here, and its name to the disk. */
    fun settle(file: Path) {
        FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }
        settleFolder(file)
    }

    /** The names in [file]'s folder, where a folder can be forced (not on Windows). */
    private fun settleFolder(file: Path) {
        runCatching { FileChannel.open(file.toAbsolutePath().parent, StandardOpenOption.READ).use { it.force(true) } }
    }
}
