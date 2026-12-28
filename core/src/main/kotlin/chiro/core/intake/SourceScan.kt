package chiro.core.intake

import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrResult
import chiro.core.text.PdfInspection
import chiro.core.vault.FileNames
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path

/** A Markdown file in the source: its own frontmatter and body, or why it stays out. */
internal sealed interface SourceNote {
    data class Note(
        val data: Map<String, Any?>,
        val body: String,
    ) : SourceNote

    data class Unusable(
        val reason: String,
    ) : SourceNote
}

/** A source file on its way in: where it goes, when the mapping or its ID number says so, and its text. */
internal class ImportCandidate(
    val relative: String,
    val file: Path,
    val own: SourceNote.Note?,
    val target: String,
    val isNew: Boolean,
    /** The target is a vault folder, not the inbox. */
    val certain: Boolean,
    val text: String,
    /** For a file going to the inbox: the vault category its source folder names. */
    val hint: String?,
    /** For a file going to the inbox: the named folder without an ID number it lies in, below its category. */
    val group: String?,
    val ocrNeed: OcrCheck.Need? = null,
    val ocr: OcrResult? = null,
    val ocrPages: Int = 0,
    val ocrOff: String? = null,
    /** For a PDF its check flags: what it found. */
    val flagged: PdfInspection? = null,
) {
    val name: String get() = FileNames.nfc(file.fileName.toString())
    val extension: String get() = name.substringAfterLast('.', "").lowercase()
    val exampleId: String get() = "import:$relative"

    /** What the suggester learns from this file: its folder, and what its name and text say. */
    fun example() =
        Example(
            id = exampleId,
            folder = target,
            text = text,
            title =
                own?.data?.get("title")?.toString()
                    ?: FromName.parse(name.substringBeforeLast('.')).title.ifBlank { null },
            correspondent = own?.data?.get("correspondent")?.toString() ?: Suggester.letterhead(text),
            type = own?.data?.get("type")?.toString() ?: Suggester.typeOf(text),
        )
}

/** What the first pass over a source found: [candidates] to import from it, and what stays out, with why. */
internal class SourceScan(
    val snapshot: VaultSnapshot,
    val candidates: List<ImportCandidate>,
    val skipped: Map<String, String>,
)
