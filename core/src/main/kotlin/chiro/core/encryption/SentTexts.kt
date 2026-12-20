package chiro.core.encryption

import chiro.core.journal.AuditLog
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * The texts in `.chiro/sent/` that may hold some of a document's text: what a model was sent,
 * and what it sent back, kept there for `keep_sent` days so the owner can read what left. The
 * cloud classifier's calls name the documents they were about; a chat's calls do not, so of a
 * chat that was given a document (found, listed or read) everything it sent from then on counts.
 * When a document is encrypted, these go with the rest of what the cache held of it; the audit
 * log's records stay, and say that the text is no longer kept.
 *
 * Read once for a plan, and only when `.chiro/sent/` holds anything.
 */
class SentTexts(
    private val root: Path,
    /** The vault's `audit/` folder; null when it has none. */
    private val audit: Path?,
) {
    private val byDocument: Map<String, Set<Path>> by lazy { runCatching { index() }.getOrDefault(emptyMap()) }

    /** The kept texts that may hold text of the document [id]. */
    fun of(id: String): Set<Path> = byDocument[id].orEmpty()

    private fun index(): Map<String, Set<Path>> {
        val sent = root.resolve(".chiro").resolve(AuditLog.SENT)
        if (audit == null || !audit.isDirectory() || !sent.isDirectory()) return emptyMap()
        val entries = sent.listDirectoryEntries()
        // A call's texts are named after its request: `<request>.txt` and `<request>.reply.txt`.
        val calls = entries.filter { it.isRegularFile() }.groupBy { it.name.take(REQUEST) }
        val chats = entries.filter { it.isDirectory() }.associate { it.name to it.listDirectoryEntries() }
        if (calls.isEmpty() && chats.values.all { it.isEmpty() }) return emptyMap()
        val found = mutableMapOf<String, MutableSet<Path>>()
        for (record in AuditLog(audit).read()) {
            val named = listOfNotNull(record.doc) + record.docs.orEmpty()
            if (named.isEmpty()) continue
            val texts =
                calls[record.request].orEmpty() +
                    // Request ids sort by time: what the chat sent after this answer.
                    chats[
                        record.by.removePrefix(
                            "client:",
                        ),
                    ].orEmpty().filter { it.name.take(REQUEST) >= record.request }
            if (texts.isNotEmpty()) named.forEach { found.getOrPut(it) { mutableSetOf() } += texts }
        }
        return found
    }

    private companion object {
        /** The length of a request id, a ULID. */
        const val REQUEST = 26
    }
}
