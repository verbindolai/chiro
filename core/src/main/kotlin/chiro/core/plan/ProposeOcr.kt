package chiro.core.plan

import chiro.core.ocr.OcrCheck
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import kotlin.io.path.isRegularFile

// What [Proposal] checks before OCR changes a document, or is undone.

internal fun Proposal.checkOcr(op: Ocr) {
    val doc = document(op.doc) ?: return
    val file = created[op.doc] ?: root.resolve(doc.path)
    val base = root.toAbsolutePath().normalize()
    val staged = op.pdf?.let { base.resolve(it).normalize() }
    val off = OcrCheck.offBy(doc.location.folder, snapshot.folderNotes)
    when {
        client -> refuse("only chiro and you run OCR")
        doc.encrypted -> refuse("${doc.fileName} is encrypted; chiro cannot read it")
        doc.kind != Document.Kind.FILE -> refuse("${doc.fileName} is a Markdown document")
        doc.location.zone == Location.Zone.TRASH -> refuse("${doc.fileName} is in the trash")
        doc.meta.ocr == true -> refuse("${doc.fileName} has OCR text already")
        // A folder note with `ocr: off` holds for every path; apply checks it again.
        off != null -> refuse("OCR is off in $off (ocr: off), so ${doc.fileName} gets none")
        !file.isRegularFile() || VaultScanner.sha256(file) != op.input ->
            refuse("${doc.fileName} changed since OCR read it")
        staged != null && op.text != null -> refuse("OCR gives a PDF or a text, not both")
        op.flags.any { it !in Flags.ALL } -> refuse("unknown flags ${op.flags - Flags.ALL.toSet()}")
        staged != null -> {
            val info = OcrCheck.pdf(file)
            when {
                !OcrCheck.isPdf(doc.fileName) -> refuse("${doc.fileName} is not a PDF")
                // A PDF with text, or with a signature, is never rewritten.
                doc.meta.signed || info == null || info.signed || info.encrypted ->
                    refuse("${doc.fileName} is signed, encrypted or unreadable; it is never rewritten")
                info.hasText -> refuse("${doc.fileName} has a text layer; it is never rewritten")
                !(
                    staged.startsWith(base.resolve(PlanEngine.OCR_STAGING)) ||
                        staged.startsWith(base.resolve(".trash"))
                ) -> refuse("${op.pdf} is not a file chiro made")
                !staged.isRegularFile() -> refuse("${op.pdf} does not exist")
                else -> {
                    pin(op.pdf)
                    if (op.pdf.startsWith(".trash/")) pin("${op.pdf}.md")
                    effects +=
                        Effect(
                            index,
                            op.doc,
                            "OCR ${doc.fileName}: a PDF/A with a text layer replaces the scan, " +
                                "which goes to the trash",
                        )
                }
            }
        }
        // An image's text, or a scan's when OCRmyPDF could not make a valid PDF of it.
        !op.text.isNullOrBlank() ->
            if (!OcrCheck.isImage(doc.fileName) && !OcrCheck.isPdf(doc.fileName)) {
                refuse("${doc.fileName} is neither an image nor a PDF")
            } else {
                val stays = if (OcrCheck.isPdf(doc.fileName)) "; the PDF stays as it is" else ""
                effects +=
                    Effect(
                        index,
                        op.doc,
                        "OCR ${doc.fileName}: ${op.text.length} characters of text into its notes file$stays",
                    )
            }
        else ->
            effects +=
                Effect(index, op.doc, "OCR found no text in ${doc.fileName}; mark it ocr: false")
    }
}

internal fun Proposal.checkUnocr(op: Unocr) {
    val doc = document(op.doc) ?: return
    val entry = op.from?.let { current[it] ?: byId[it] }
    op.from?.let { id ->
        byId[id]?.let { e -> filesOf(e).forEach(::pin) }
    }
    when {
        client -> refuse("only chiro and you undo OCR")
        // The scan would come back under the name of an encrypted file, and stay plain.
        doc.encrypted ->
            refuse(
                "${doc.fileName} is encrypted; chiro cannot read it, and what OCR " +
                    "added went when it was encrypted",
            )
        entry?.encrypted == true ->
            refuse(
                "the scan of ${doc.fileName} in the trash is encrypted; it is " +
                    "decrypted with the document",
            )
        doc.kind != Document.Kind.FILE -> refuse("${doc.fileName} is a Markdown document")
        op.from != null && entry == null ->
            refuse("the scan of ${doc.fileName} is no longer in the trash (purged or restored)")
        entry != null && entry.location.zone != Location.Zone.TRASH ->
            refuse("the scan of ${doc.fileName} is no longer in the trash (restored)")
        entry != null && entry.meta.raw[NotesMeta.REPLACED_BY] != op.doc ->
            refuse("trash entry ${op.from} does not hold an earlier file of ${doc.fileName}")
        else ->
            effects +=
                Effect(
                    index,
                    op.doc,
                    if (entry != null) {
                        "undo OCR of ${doc.fileName}: the scan comes back from the trash, the PDF/A goes there"
                    } else {
                        "undo OCR of ${doc.fileName}"
                    },
                )
    }
}
