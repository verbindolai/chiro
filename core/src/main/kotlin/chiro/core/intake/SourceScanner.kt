package chiro.core.intake

import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrResult
import chiro.core.service.VaultService
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterException
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Reads the folder [source] an import comes from: which files may come in, where the [mapping] or
 * their ID number puts them, and what they say. Writes nothing.
 */
internal class SourceScanner(
    private val service: VaultService,
    private val source: Path,
    private val mapping: ImportMapping,
    /** Reads a scan without text, or an image, as the [Importer] says; null leaves them unread. */
    private val ocr: ((Path, OcrCheck.Need) -> OcrResult?)?,
) {
    /** The first pass: every source file with its target, if certain, and its text; or why it stays out. */
    fun scan(): SourceScan {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val idFolders = vaultIdFolders(snapshot.folderNotes.keys + snapshot.documents.map { it.location.folder })
        val inbox =
            (snapshot.folderNotes.keys + snapshot.documents.map { it.location.folder })
                .firstOrNull { Location.of(it).zone == Location.Zone.INBOX }
                ?: "00-09 System/02 Eingang"
        val vaultFolders = Suggester.folders(snapshot).map { Location.of(it) }.filter { it.zone == Location.Zone.VAULT }
        val extractor = TextExtractor(source)
        val candidates = mutableListOf<ImportCandidate>()
        val skipped = sortedMapOf<String, String>()

        for (file in files()) {
            // As on disk, to read the file; in NFC for everything else.
            val onDisk = source.relativize(file).joinToString("/")
            val relative = FileNames.nfc(onDisk)
            val folder = relative.substringBeforeLast('/', "")
            val name = FileNames.nfc(file.fileName.toString())
            val extension = name.substringAfterLast('.', "").lowercase()
            val skip =
                when {
                    mapping.skips(relative) -> "left out by the mapping"
                    else -> refusal(extension)
                }
            val note = if (skip == null && extension == "md") readNote(file) else null
            val reason = skip ?: (note as? SourceNote.Unusable)?.reason
            if (reason != null) {
                skipped[relative] = reason
                continue
            }
            val own = note as? SourceNote.Note
            val certain = targetFor(folder, idFolders)
            val (target, isNew) = certain ?: (inbox to false)
            val kind = if (own != null) Document.Kind.MARKDOWN else Document.Kind.FILE
            val read = extractor.read(Document(onDisk, null, Location(folder), NotesMeta(emptyMap()), kind))
            val layer = read.text
            // A scan without a text layer, or an image: its text comes from OCR, if there is OCR and
            // no folder note above its vault folder says `ocr: off` (never the inbox).
            val job = if (own == null && layer.isBlank()) OcrCheck.job(file) else null
            val off = if (job != null) OcrCheck.offBy(target, snapshot.folderNotes) else null
            val ocrResult = if (off == null) job?.let { ocr?.invoke(file, it.need) } else null
            val text = ocrResult?.text?.takeIf { it.isNotBlank() } ?: layer
            val hint = if (certain == null) hint(folder, vaultFolders) else null
            val group =
                folder
                    .split('/')
                    .getOrNull(2)
                    ?.takeIf {
                        hint != null &&
                            Location.of(hint).category != null &&
                            Location.of(folder).category != null
                    }
                    // An ID folder in the wrong category ("83.02 X" in 82) is still named X.
                    ?.replaceFirst(ID_PREFIX, "")
                    ?.ifBlank { null }
            candidates +=
                ImportCandidate(
                    relative,
                    file,
                    own,
                    target,
                    isNew,
                    certain != null,
                    text,
                    hint,
                    group,
                    job?.need,
                    ocrResult,
                    job?.pages ?: 0,
                    off,
                    read.pdf?.takeIf { it.flags.isNotEmpty() },
                )
        }
        return SourceScan(snapshot, candidates, skipped)
    }

    /** The vault category, else area, that a source folder has the number of: where its files belong. */
    private fun hint(
        folder: String,
        vault: List<Location>,
    ): String? {
        val source = Location.of(folder)
        source.category?.let { c -> return vault.firstOrNull { it.category?.number == c.number }?.chain?.get(1) }
        val area = source.area?.takeIf { it.digit != 0 } ?: return null
        return vault.firstOrNull { it.area?.digit == area.digit }?.chain?.get(0)
    }

    private fun readNote(file: Path): SourceNote {
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return SourceNote.Unusable("not UTF-8 text")
        val frontmatter =
            try {
                Frontmatter.parse(text)
            } catch (e: FrontmatterException) {
                return SourceNote.Unusable("its frontmatter is not valid YAML")
            }
        val body = frontmatter?.body ?: text
        if (body.isBlank()) return SourceNote.Unusable("an empty note")
        return SourceNote.Note(frontmatter?.data ?: emptyMap(), body)
    }

    /** The vault folder for a source folder: the mapping, else the ID with the same number. */
    private fun targetFor(
        folder: String,
        idFolders: Map<String, String>,
    ): Pair<String, Boolean>? {
        mapping.targetOf(folder)?.let { to -> return to to !Files.isDirectory(service.vault.resolve(to)) }
        val code = folder.split('/').firstNotNullOfOrNull { ID_CODE.find(it)?.value } ?: return null
        return idFolders[code]?.let { it to false }
    }

    /** "11.01" to the vault's ID folder with that number. */
    private fun vaultIdFolders(folders: Collection<String>): Map<String, String> =
        folders
            .map { Location.of(it) }
            .filter { it.zone == Location.Zone.VAULT && it.id != null }
            .associate { location -> location.id!!.code to location.chain[2] }

    private fun files(): List<Path> {
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ) = if (dir != source &&
                    dir.fileName.toString().startsWith(".")
                ) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isRegularFile && !VaultScanner.isIgnored(file.fileName.toString())) found.add(file)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return found.sortedBy { source.relativize(it).toString() }
    }

    companion object {
        /** The number an ID folder's name begins with. */
        val ID_CODE = Regex("""^\d\d\.\d\d(?= )""")
        private val ID_PREFIX = Regex("""^\d\d\.\d\d\s+""")
        private val CANVAS = setOf("canvas")
        private val CODE = setOf("exe", "dll", "pdb", "node", "map", "js", "css", "class", "jar", "sh", "bat", "py")

        /** Why no file with this [extension] comes in; null for one that may. */
        fun refusal(extension: String): String? =
            when (extension) {
                in CANVAS -> "an Obsidian canvas, not a document"
                in CODE -> "code or an app file, not a document"
                else -> null
            }
    }
}
