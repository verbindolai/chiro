package chiro.core.intake

import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrResult
import chiro.core.vault.Location
import kotlinx.serialization.json.JsonElement
import java.nio.file.Path

data class ImportItem(
    /** Relative to the source root, in Unicode NFC. */
    val relative: String,
    /** Vault-relative ID folder, or the inbox. */
    val folder: String,
    val name: String,
    val set: Map<String, JsonElement>,
    /** The ID folder does not exist yet. */
    val newFolder: Boolean,
    /** What a reviewer should check; they become the plan's risks. */
    val warnings: List<String> = emptyList(),
    /** What chiro suggests for it; for a file going to the inbox, where it should be filed. */
    val suggestion: FilingSuggestion? = null,
    /** A scan without text or an image: what OCR it needs. */
    val ocrNeed: OcrCheck.Need? = null,
    /** Its OCR, done while planning; the plan puts it in place right after the import. */
    val ocr: OcrResult? = null,
    /** For a file that needs OCR: how many pages OCR reads in it (an image is one). */
    val ocrPages: Int = 0,
    /** For a file that needs OCR: the vault folder whose note says `ocr: off` above its folder; it gets none. */
    val ocrOff: String? = null,
    /** The source file as it is on disk, where its name may be decomposed; null: [relative] in the source. */
    val file: Path? = null,
    /** Its id, given while planning when the cloud classifier's audit record names it. */
    val id: String? = null,
) {
    val toInbox get() = Location.of(folder).zone == Location.Zone.INBOX
}

data class ImportPreview(
    val items: List<ImportItem>,
    /** Relative path to why it is not imported. */
    val skipped: Map<String, String>,
    /** Each source's own suggestion for the files going to the inbox, by relative path. */
    val kept: Map<String, KeptSuggestion> = emptyMap(),
) {
    /** The files going to the inbox and what chiro suggests for them. */
    val inbox: InboxSummary
        get() {
            val waiting = items.filter { it.toInbox }
            val folders = waiting.mapNotNull { it.suggestion?.folder }
            return InboxSummary(
                files = waiting.size,
                withFolder = folders.size,
                newFolders = waiting.count { it.suggestion?.newFolder == true },
                byCategory =
                    folders
                        .groupingBy { it.split('/').take(2).joinToString("/") }
                        .eachCount()
                        .entries
                        .sortedByDescending { it.value }
                        .associate { it.key to it.value },
            )
        }
}

data class InboxSummary(
    val files: Int,
    /** Files with a suggested folder, existing or new. */
    val withFolder: Int,
    /** Files whose suggested folder is a new ID. */
    val newFolders: Int,
    /** Suggested folders per category, most first: one category taking most is a warning sign. */
    val byCategory: Map<String, Int>,
)
