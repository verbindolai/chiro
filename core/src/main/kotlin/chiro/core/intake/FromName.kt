package chiro.core.intake

import chiro.core.vault.FileNames
import java.time.LocalDate

/** What an old, hand-made file name already says: a date in any of the usual forms, and the rest as title. */
data class FromName(
    val date: LocalDate?,
    val title: String,
) {
    /**
     * The title without a leading `<correspondent> - `: a name that is canonical already
     * (`2026-01-31 Sender - Title`) would get its sender twice, since the new name puts it in front.
     */
    fun titleWithout(correspondent: String?): String {
        val sender = correspondent?.trim()?.ifEmpty { null } ?: return title
        // As the canonical name writes it: characters a file name cannot hold become hyphens.
        val written = sender.map { if (it in FileNames.FORBIDDEN) '-' else it }.joinToString("")
        return listOf(sender, written)
            .firstOrNull { title.startsWith("$it - ", ignoreCase = true) }
            ?.let { title.substring(it.length + 3).trim() }
            ?.ifEmpty { null }
            ?: title
    }

    companion object {
        private val patterns =
            listOf(
                Regex("""^(\d{4})[-._](\d{2})[-._](\d{2})""") to
                    { m: MatchResult -> Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3]) },
                Regex("""^(\d{2})\.(\d{2})\.(\d{4})""") to
                    { m: MatchResult -> Triple(m.groupValues[3], m.groupValues[2], m.groupValues[1]) },
                Regex("""^(\d{4})(\d{2})(\d{2})(?!\d)""") to
                    { m: MatchResult -> Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3]) },
            )

        /** Times and scanner prefixes after the date: "-143205-Scan_", " 10-42_Seite_1". */
        private val NOISE = Regex("""^[\s_.-]*(\d{2}[-.]?\d{2}([-.]?\d{2})?)?[\s_.-]*(Scan_)?""")

        fun parse(stem: String): FromName {
            for ((regex, parts) in patterns) {
                val m = regex.find(stem) ?: continue
                val (y, mo, d) = parts(m)
                val date = runCatching { LocalDate.of(y.toInt(), mo.toInt(), d.toInt()) }.getOrNull() ?: continue
                val rest = stem.substring(m.range.last + 1).replaceFirst(NOISE, "")
                return FromName(date, clean(rest))
            }
            return FromName(null, clean(stem))
        }

        /** Underscores become spaces; hyphens stay, they are often part of the words ("Kfz-Versicherung"). */
        private fun clean(text: String) = text.replace('_', ' ').replace(Regex("""\s+"""), " ").trim(' ', '-', '.')
    }
}
