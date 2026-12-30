package chiro.core.filing

import chiro.core.intake.Suggester
import chiro.core.service.VaultService
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.VaultSnapshot

/**
 * Which filed documents a rule fits, for the owner to see before it is saved. It reads chiro's own
 * copies of their texts and changes nothing. A document whose text chiro cannot read or may not
 * (an encrypted one, one below `search: metadata`) is looked at by its file name, title and
 * correspondent alone.
 */
class FilingPreview(
    private val service: VaultService,
) {
    private val texts = TextExtractor(service.vault, service.vault.resolve(".chiro/text"))

    data class Result(
        val fits: List<Document>,
        /** Filed documents that were looked at by title and correspondent only. */
        val byTitle: Int,
    )

    fun of(
        rule: FilingRule,
        snapshot: VaultSnapshot,
    ): Result {
        val asked = (rule.conditions + rule.exceptions).map { it.where }.toSet()
        val needsText = Where.HEAD in asked || Where.TEXT in asked
        val heads =
            if (Where.HEAD in asked) service.examples.of(snapshot).associate { it.id to it.text } else emptyMap()
        var byTitle = 0
        val fits =
            Suggester.filed(snapshot).filter { d ->
                val readable = !d.meta.encrypted && !Suggester.metadataOnly(d, snapshot)
                val text =
                    when {
                        !needsText || !readable -> null
                        Where.TEXT in asked -> texts.head(d, WHOLE, snapshot.hashes[d.path], parse = false)
                        else -> heads[d.meta.id]
                    }
                if (needsText && text == null) byTitle++
                val named = listOfNotNull(d.fileName, d.meta.title, d.meta.correspondent).joinToString("\n")
                rule.fits(Looks(named, text.orEmpty(), d.meta.source))
            }
        return Result(fits, byTitle)
    }

    /** Whether [rule] fits [document], which waits in the inbox: read from the file itself. */
    fun fits(
        rule: FilingRule,
        document: Document,
    ): Boolean = rule.fits(Looks(document.fileName, document.meta.source) { texts.extract(document) })

    private companion object {
        /** More than a letter holds; a book's end decides no rule. */
        const val WHOLE = 200_000
    }
}
