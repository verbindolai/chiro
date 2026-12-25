package chiro.core.text

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The JavaScript of a PDF: actions (`/S /JavaScript`, a `/JS` entry, in an open action, a page's or
 * a field's actions, a link) and document scripts (the `/JavaScript` name tree), over every object
 * of the file. They are read, never run.
 */
internal class PdfScripts private constructor(
    /** Every script and the name tree: what makes a PDF one with JavaScript. */
    val count: Int,
    val distinct: List<PdfScript>,
    /** Distinct scripts beyond [distinct]. */
    val left: Int,
) {
    private class Reader(
        private val document: PDDocument,
    ) {
        private val seen = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())

        /** Each once, in the file's order. */
        private val scripts = mutableListOf<COSDictionary>()
        private val triggers = IdentityHashMap<COSDictionary, MutableSet<ScriptTrigger>>()
        private val catalog = document.documentCatalog.cosObject

        fun read(): PdfScripts {
            val cos = document.document
            var count = 0
            // In the file's order: the table itself is a hash map.
            for (key in cos.xrefTable.keys.sorted()) {
                val base = runCatching { cos.getObjectFromPool(key)?.`object` }.getOrNull() ?: continue
                count += visit(base, 0)
            }
            val names = catalog.getCOSDictionary(COSName.NAMES)
            if (names?.containsKey(COSName.JAVA_SCRIPT) == true) {
                count++
                documentScripts(names.getDictionaryObject(COSName.JAVA_SCRIPT), 0)
            }
            val bySource = scripts.groupBy { source(it) }
            val distinct =
                bySource.map { (source, uses) ->
                    PdfScript(
                        text = source.take(PdfInspector.MAX_SCRIPT),
                        uses = uses.size,
                        triggers = uses.flatMapTo(sortedSetOf()) { triggers[it].orEmpty() },
                        cut = (source.length - PdfInspector.MAX_SCRIPT).coerceAtLeast(0),
                    )
                }
            // Those that run by themselves first, then the rarest: what is odd is never what is left out.
            val sorted = distinct.sortedWith(compareBy({ s -> s.triggers.none { it.automatic } }, { it.uses }))
            var characters = 0
            val kept =
                sorted.takeWhile {
                    characters += it.text.length
                    characters <= PdfInspector.MAX_SCRIPTS
                }
            return PdfScripts(count, kept, sorted.size - kept.size)
        }

        /** Counts the scripts in [base] and the direct objects inside it; indirect ones are visited on their own. */
        private fun visit(
            base: COSBase,
            depth: Int,
        ): Int {
            if (depth > MAX_DEPTH) return 0
            return when (base) {
                is COSDictionary -> {
                    val script = base.containsKey(COSName.JS) || base.getCOSName(COSName.S) == COSName.JAVA_SCRIPT
                    if (script && seen.add(base)) scripts += base
                    pointers(base)
                    (if (script) 1 else 0) + base.entrySet().sumOf { (_, value) -> nested(value, depth) }
                }
                is COSArray -> base.sumOf { nested(it, depth) }
                else -> 0
            }
        }

        private fun nested(
            value: COSBase?,
            depth: Int,
        ) = if (value is COSDictionary || value is COSArray) visit(value, depth + 1) else 0

        /** Notes what runs the actions [holder] points to. */
        private fun pointers(holder: COSDictionary) {
            if (holder === catalog) mark(holder.getDictionaryObject(COSName.OPEN_ACTION), ScriptTrigger.OPEN)
            val field = holder.getCOSName(COSName.SUBTYPE) == COSName.WIDGET || holder.containsKey(COSName.FT)
            mark(holder.getDictionaryObject(COSName.A), if (field) ScriptTrigger.FIELD else ScriptTrigger.LINK)
            val more = holder.getDictionaryObject(COSName.AA) as? COSDictionary ?: return
            val ofPage = holder.getCOSName(COSName.TYPE) == COSName.PAGE
            for (event in more.keySet()) {
                val trigger =
                    when {
                        holder === catalog -> ScriptTrigger.FILE
                        ofPage || event.name in PAGE_EVENTS -> ScriptTrigger.PAGE
                        holder.getCOSName(COSName.SUBTYPE) == COSName.LINK -> ScriptTrigger.LINK
                        else -> ScriptTrigger.FIELD
                    }
                mark(more.getDictionaryObject(event), trigger)
            }
        }

        /** [action] runs on [trigger], and so do the actions after it (`/Next`). */
        private fun mark(
            action: COSBase?,
            trigger: ScriptTrigger,
        ) {
            val waiting = ArrayDeque(listOfNotNull(action))
            while (waiting.isNotEmpty()) {
                when (val next = waiting.removeFirst()) {
                    is COSDictionary ->
                        if (triggers.getOrPut(next) { mutableSetOf() }.add(trigger)) {
                            next.getDictionaryObject(COSName.NEXT)?.let { waiting += it }
                        }
                    is COSArray -> (0 until next.size()).mapNotNullTo(waiting) { next.getObject(it) as? COSDictionary }
                }
            }
        }

        /** The name tree of the document scripts, which run when the PDF opens. */
        private fun documentScripts(
            node: COSBase?,
            depth: Int,
        ) {
            if (node !is COSDictionary || depth > MAX_DEPTH) return
            (node.getDictionaryObject(COSName.NAMES) as? COSArray)?.let { mark(it, ScriptTrigger.OPEN) }
            (node.getDictionaryObject(COSName.KIDS) as? COSArray)?.let { kids ->
                for (i in 0 until kids.size()) documentScripts(kids.getObject(i), depth + 1)
            }
        }

        private fun source(script: COSDictionary): String =
            runCatching {
                when (val js = script.getDictionaryObject(COSName.JS)) {
                    is COSString -> js.string
                    is COSStream -> js.toTextString()
                    else -> ""
                }
            }.getOrDefault("").trim()
    }

    companion object {
        val NONE = PdfScripts(0, emptyList(), 0)

        fun of(document: PDDocument): PdfScripts = Reader(document).read()

        private const val MAX_DEPTH = 32

        /** An annotation's events for its page: opened, closed, visible, no longer visible. */
        private val PAGE_EVENTS = setOf("PO", "PC", "PV", "PI")
    }
}
