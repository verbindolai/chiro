package chiro.core.text

/** Which files chiro can look into, by their name's ending. */
object FileKinds {
    /** PDFs, images and text: chiro reads them, or shows their picture. */
    private val KNOWN =
        setOf("pdf", "png", "jpg", "jpeg", "heic", "heif", "webp", "tif", "tiff", "gif", "bmp", "txt", "md")

    /**
     * Whether chiro can say nothing of what the file [name] holds: a spreadsheet, an archive, another
     * app's export. No check has read it, and only its name says where it belongs.
     */
    fun opaque(name: String): Boolean = name.substringAfterLast('.', "").lowercase() !in KNOWN
}
