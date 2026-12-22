package chiro.core.encryption

import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaWriterFactory
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.inputStream

/** age files as chiro writes them for encrypted documents: binary, to one X25519 recipient. */
object AgeFile {
    /** What every binary age file starts with. */
    private val HEADER = "age-encryption.org/v1\n".toByteArray(Charsets.US_ASCII)

    /**
     * Encrypts [source] to [recipient] into [target], which must not exist, reading and writing in
     * pieces: a scan of some hundred megabytes never lies in memory. The private key is not on
     * the server; nothing here can decrypt.
     */
    fun encrypt(
        source: Path,
        target: Path,
        recipient: String,
    ) {
        val writer = X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(recipient)
        FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { file ->
            // Closing the encrypting channel writes the last piece; the file stays open for the sync after it.
            StandardEncryptingChannelFactory().newEncryptingChannel(KeptOpen(file), listOf(writer)).use { channel ->
                source.inputStream().use { it.transferTo(Channels.newOutputStream(channel)) }
            }
            file.force(true)
        }
    }

    /** [channel] for a writer that closes what it writes to: its close leaves the file open. */
    private class KeptOpen(
        private val channel: FileChannel,
    ) : WritableByteChannel {
        private var open = true

        override fun write(source: ByteBuffer): Int = channel.write(source)

        override fun isOpen(): Boolean = open && channel.isOpen

        override fun close() {
            open = false
        }
    }

    /** Whether [recipient] is a public key age can encrypt to. */
    fun isRecipient(recipient: String): Boolean =
        Encryption.RECIPIENT.matches(recipient) &&
            runCatching { X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(recipient) }.isSuccess

    /** Whether [file] starts as an age file does. */
    fun isAge(file: Path): Boolean =
        runCatching {
            Files.newInputStream(file).use { it.readNBytes(HEADER.size).contentEquals(HEADER) }
        }.getOrDefault(false)
}
