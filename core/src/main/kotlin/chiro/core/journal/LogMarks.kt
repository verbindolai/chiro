package chiro.core.journal

import java.nio.file.Files
import java.nio.file.Path

/**
 * What a log's month files were last found to hold, kept while the service runs and nowhere on
 * disk: for each file as it was then, by its size and time of change, the documents it holds
 * text of. When a document is encrypted, its text leaves the logs; with these marks only the
 * months that hold some of it are read for that, and those that changed since, not every month
 * since the vault's first. A full sync clears them and reads every file again.
 */
class LogMarks {
    /** A file's size and time of change: what tells that it is still the file that was read. */
    data class Stamp(
        val size: Long,
        val modified: Long,
    ) {
        companion object {
            fun of(file: Path): Stamp? =
                runCatching { Stamp(Files.size(file), Files.getLastModifiedTime(file).toMillis()) }.getOrNull()
        }
    }

    private class Mark(
        val stamp: Stamp,
        val documents: Set<String>,
    )

    private val marks = HashMap<Path, Mark>()

    /**
     * False only when [file] is as it was when last read and held nothing of [documents] then:
     * it need not be read for them. True for a file never read, and for one that changed.
     */
    @Synchronized
    fun mayHold(
        file: Path,
        documents: Set<String>,
    ): Boolean {
        val mark = marks[file] ?: return true
        if (mark.stamp != Stamp.of(file)) {
            marks.remove(file)
            return true
        }
        return documents.any { it in mark.documents }
    }

    /**
     * Notes that [file] holds text of [documents] and of no other, as it was at [stamp]: taken
     * before the file was read, so a line added meanwhile makes the mark an old one. A null
     * [stamp] forgets the file: it is read every time (one with a line chiro could not read).
     */
    @Synchronized
    fun note(
        file: Path,
        stamp: Stamp?,
        documents: Set<String>,
    ) {
        if (stamp == null) marks.remove(file) else marks[file] = Mark(stamp, documents.toSet())
    }

    @Synchronized
    fun clear() = marks.clear()
}
