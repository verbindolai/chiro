package chiro.server.web

import chiro.core.text.PdfInspection
import chiro.core.text.PdfInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * What chiro's PDF check finds in a file, for the pages that show it to the owner. The check reads
 * the whole PDF, which takes long for a book, so it never runs on a thread that answers requests,
 * and only one runs at a time: several books at once would need too much memory. The last [KEPT]
 * results are kept by the file's SHA-256, without the PDF's text.
 */
class PdfChecks(
    private val inspect: (Path) -> PdfInspection? = PdfInspector::inspect,
) {
    private class Result(
        val inspection: PdfInspection?,
    )

    private val one = Mutex()
    private val kept =
        object : LinkedHashMap<String, Result>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Result>) = size > KEPT
        }

    /** What the check finds in [file], whose bytes have [sha256] if that is known; null when chiro cannot read it. */
    suspend fun of(
        file: Path,
        sha256: String?,
    ): PdfInspection? {
        known(sha256)?.let { return it.inspection }
        return one.withLock {
            // Whoever waited for the same file finds its result here.
            val result =
                known(sha256)
                    ?: Result(withContext(Dispatchers.IO) { inspect(file) }?.copy(text = "")).also { keep(sha256, it) }
            result.inspection
        }
    }

    private fun known(sha256: String?): Result? = sha256?.let { synchronized(kept) { kept[it] } }

    private fun keep(
        sha256: String?,
        result: Result,
    ) {
        if (sha256 != null) synchronized(kept) { kept[sha256] = result }
    }

    companion object {
        const val KEPT = 100
    }
}
