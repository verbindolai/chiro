package chiro.core.service

import chiro.core.init.NotAVault
import chiro.core.vault.CacheDir
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Serialises vault writers across processes (the server's watcher and a `chiro` command in the
 * same container) with a lock on `.chiro/lock`; re-entrant within a thread. Refused with
 * [NotAVault] on a folder that holds files but no vault: every write of [VaultService]
 * starts here, so nothing is written there, not even `.chiro/`.
 */
internal class VaultLock(
    private val vault: Path,
    private val cacheDir: Path,
) {
    fun <T> held(block: () -> T): T {
        // In-process first: a second file lock in the same JVM throws instead of waiting.
        val local = LOCKS.computeIfAbsent(vault.toAbsolutePath().normalize()) { ReentrantLock() }
        local.lock()
        try {
            if (local.holdCount > 1) return block()
            NotAVault.of(vault)?.let { throw it }
            CacheDir.ensure(cacheDir)
            val lockFile = cacheDir.resolve("lock")
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use { return block() }
            }
        } finally {
            local.unlock()
        }
    }

    private companion object {
        val LOCKS = ConcurrentHashMap<Path, ReentrantLock>()
    }
}
