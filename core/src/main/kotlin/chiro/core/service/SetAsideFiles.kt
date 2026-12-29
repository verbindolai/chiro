package chiro.core.service

import chiro.core.plan.PlanEngine
import chiro.core.vault.CacheDir
import chiro.core.vault.Document
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * The files that wait in `.chiro/` while a plan encrypts or decrypts their document: plain ones an
 * `encrypt` set aside, and those the owner's browser decrypted for a `decrypt`. They are cleared
 * once the vault holds the document whole; until then they may be the only copy.
 */
internal class SetAsideFiles(
    private val vault: Path,
    private val cacheDir: Path,
) {
    private val logger = System.getLogger("chiro.vault")

    /**
     * A plain file an `encrypt` set aside in `.chiro/encrypting/` and did not clear: chiro
     * stopped in the middle, or a plan broke off and could not put it back. It goes only when
     * the vault holds its document whole, encrypted from these bytes or plain with them; a file
     * chiro cannot account for that way may be the only copy, and stays (`chiro doctor` names it).
     */
    fun clearEncrypting(current: VaultSnapshot) {
        val staging = vault.resolve(PlanEngine.ENCRYPT_STAGING)
        if (!staging.exists()) return
        runCatching {
            for (plan in staging.listDirectoryEntries()) {
                for (held in plan.takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty()) {
                    val doc = current.document(held.name)
                    val there = doc != null && vault.resolve(doc.path).isRegularFile()
                    val hash = if (there) VaultScanner.sha256(held) else null
                    val whole =
                        doc != null &&
                            hash != null &&
                            (if (doc.encrypted) doc.meta.plainSha256 else current.hashes[doc.path]) == hash
                    if (whole) {
                        Files.delete(held)
                    } else {
                        logger.log(
                            System.Logger.Level.WARNING,
                            "kept ${vault.relativize(held)}: a plain file set aside while it was encrypted, and " +
                                "the vault does not hold its document whole. It may be the only copy",
                        )
                    }
                }
                if (plan.isDirectory() && plan.listDirectoryEntries().isEmpty()) Files.delete(plan)
            }
            if (staging.listDirectoryEntries().isEmpty()) Files.delete(staging)
        }.onFailure { logger.log(System.Logger.Level.WARNING, "could not clear ${PlanEngine.ENCRYPT_STAGING}", it) }
    }

    /** Clears what waited for a `decrypt` of every plan that is not in [waiting] ([clearDecrypted]). */
    fun clearDecryptedExcept(
        waiting: Set<String>,
        current: VaultSnapshot,
    ) {
        runCatching {
            cacheDir.resolve(DECRYPT).takeIf { it.exists() }?.listDirectoryEntries()?.forEach {
                if (it.name !in waiting) clear(it, current)
            }
        }
    }

    /** Clears what waited for the `decrypt` of plan [planId], which is decided. */
    fun clearDecrypted(
        planId: String,
        current: VaultSnapshot?,
    ) {
        runCatching { clear(cacheDir.resolve(DECRYPT).resolve(planId), current) }
    }

    /**
     * Clears [dir], what waited in `.chiro/decrypt/` for a plan that is decided: the plain files
     * the browser handed over go, and an encrypted file a `decrypt` set aside goes only when the
     * vault holds its document's file; else it may be the only copy, and stays.
     */
    private fun clear(
        dir: Path,
        current: VaultSnapshot?,
    ) {
        if (!dir.isDirectory()) return
        for (file in dir.listDirectoryEntries()) {
            val cipher = file.name.endsWith(Document.AGE)
            val doc = if (cipher) current?.document(file.name.removeSuffix(Document.AGE)) else null
            if (!cipher || (doc != null && vault.resolve(doc.path).isRegularFile())) {
                file.toFile().deleteRecursively()
            } else {
                logger.log(
                    System.Logger.Level.WARNING,
                    "kept ${vault.relativize(file)}: an encrypted file set aside while it was decrypted, and " +
                        "the vault does not hold its document's file. It may be the only copy",
                )
            }
        }
        if (dir.listDirectoryEntries().isEmpty()) Files.delete(dir)
    }

    /**
     * Keeps [input], the plain file of [doc] that the owner's browser decrypted for plan [planId],
     * in `.chiro/decrypt/`. Takes only bytes whose SHA-256 is the document's `plain_sha256`; throws
     * [IllegalArgumentException], saying why, for anything else.
     */
    fun keepDecrypted(
        planId: String,
        docId: String,
        doc: Document,
        input: InputStream,
    ) {
        val expected = doc.meta.plainSha256
        require(doc.encrypted && expected != null && ID.matches(planId) && ID.matches(docId)) {
            "${doc.fileName} is not a file chiro encrypted"
        }
        // A plain file is never longer than its encrypted one.
        val limit = runCatching { Files.size(vault.resolve(doc.path)) }.getOrDefault(0L)
        val dir = cacheDir.resolve(DECRYPT).resolve(planId)
        CacheDir.ensure(cacheDir)
        Files.createDirectories(dir)
        val part = Files.createTempFile(dir, "$docId-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            Files.newOutputStream(part).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= limit) { "that is not the file of ${doc.plainName}: it is longer" }
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            require(hash == expected) {
                "that is not the file of ${doc.plainName}: its SHA-256 is not the one chiro kept when it encrypted it"
            }
            Files.move(part, dir.resolve(docId), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(part)
        }
    }

    /** Whether the plain file of [docId] waits for plan [planId] ([keepDecrypted]). */
    fun hasDecrypted(
        planId: String,
        docId: String,
    ): Boolean =
        ID.matches(planId) &&
            ID.matches(docId) &&
            cacheDir
                .resolve(DECRYPT)
                .resolve(planId)
                .resolve(docId)
                .exists()

    private companion object {
        /** In `.chiro/`: the files the owner's browser decrypted, by plan and document. */
        const val DECRYPT = "decrypt"

        /** A plan's or a document's id: a ULID. */
        val ID = Regex("[0-9A-HJKMNP-TV-Z]{26}")
    }
}
