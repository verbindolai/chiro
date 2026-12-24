package chiro.core.text

import chiro.core.plan.SetMetadata
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * PDFs in a vault whose check finds more than their `flags` say:
 * documents filed before the check existed, or changed outside chiro since. `chiro doctor` lists
 * them as notices; `chiro flags` proposes one plan that adds what is missing. Filed documents and
 * the inbox count, the trash does not, and neither does a flag you cleared for the document's
 * present bytes (`injection_cleared`, `hidden_text_cleared`, `javascript_cleared`).
 */
object PdfFlags {
    /** A document, what its check found, and the flags its notes do not have yet. */
    data class Missing(
        val document: Document,
        /** What the check found, for a reviewer ([PdfInspection.describe]). */
        val description: String,
        val flags: List<String>,
    ) {
        /** The operation that adds [flags] to the document's own. */
        fun op(): SetMetadata =
            SetMetadata(document.meta.id!!, set = Flags.metadata(Flags.union(document.meta.flags, flags)))
    }

    /** A document whose check found flags you cleared for its present bytes: it is not asked about. */
    data class Ignored(
        val document: Document,
        val description: String,
        val flags: List<String>,
    )

    /** What a check of every PDF found: the flags that miss, and those you cleared. */
    data class Found(
        val missing: List<Missing>,
        val ignored: List<Ignored>,
    )

    /** What the check of a PDF with certain bytes found: the flags it calls for and its description. */
    @Serializable
    data class Verdict(
        val flags: List<String> = emptyList(),
        val description: String = "",
        /** The PDF could not be read: it calls for nothing. */
        val unreadable: Boolean = false,
    )

    /**
     * The verdicts of earlier checks by the bytes' SHA-256, for one version of the check
     * ([PdfInspector.VERSION]), in one file of chiro's cache: a server's doctor
     * opens only PDFs whose bytes it has not checked yet. Deleting the file costs one full check.
     */
    class Verdicts(
        private val file: Path,
    ) {
        @Serializable
        private data class Stored(
            val version: Int,
            val pdfs: Map<String, Verdict> = emptyMap(),
        )

        private val known: MutableMap<String, Verdict> =
            runCatching { JSON.decodeFromString<Stored>(file.readText()) }
                .getOrNull()
                ?.takeIf { it.version == PdfInspector.VERSION }
                ?.pdfs
                ?.toMutableMap() ?: mutableMapOf()

        @Synchronized
        fun get(sha256: String): Verdict? = known[sha256]

        @Synchronized
        fun put(
            sha256: String,
            verdict: Verdict,
        ) {
            known[sha256] = verdict
        }

        /** Writes what is known of the bytes in [keep], and forgets the rest. */
        @Synchronized
        fun save(keep: Set<String>) {
            known.keys.retainAll(keep)
            file.parent.createDirectories()
            val temp = file.resolveSibling("${file.fileName}.tmp")
            temp.writeText(JSON.encodeToString(Stored.serializer(), Stored(PdfInspector.VERSION, known.toSortedMap())))
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        val exists: Boolean get() = file.exists()
    }

    /** The PDFs of [check] whose flags miss something. */
    fun missing(
        root: Path,
        snapshot: VaultSnapshot,
        verdicts: Verdicts? = null,
    ): List<Missing> = check(root, snapshot, verdicts).missing

    /**
     * Every PDF in [snapshot] (of the vault at [root]) with a notes file whose flags miss something,
     * and every one that would, had you not cleared it.
     * With [verdicts], a PDF whose bytes were checked before is not opened again. [cancelled] is
     * asked before each PDF; when it says yes, the check stops with a [CancellationException], and
     * what it learnt so far stays in [verdicts]. [progress] hears how many of how many are done.
     */
    fun check(
        root: Path,
        snapshot: VaultSnapshot,
        verdicts: Verdicts? = null,
        cancelled: () -> Boolean = { false },
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Found {
        val pdfs =
            snapshot.documents
                .filter {
                    it.kind == Document.Kind.FILE &&
                        it.notesPath != null &&
                        it.meta.id != null &&
                        it.location.zone in ZONES &&
                        it.path.endsWith(".pdf", ignoreCase = true)
                }.sortedBy { it.path }
        val found = mutableListOf<Missing>()
        val ignored = mutableListOf<Ignored>()
        try {
            pdfs.forEachIndexed { i, document ->
                if (cancelled()) throw CancellationException("cancelled")
                progress(i, pdfs.size)
                val verdict = verdict(root, document, snapshot.hashes[document.path], verdicts)
                // A document you cleared stays without the flags you cleared.
                val (cleared, open) =
                    verdict.flags
                        .filter { it !in document.meta.flags }
                        .partition { Flags.cleared(document.meta, it) }
                if (open.isNotEmpty()) found += Missing(document, verdict.description, open)
                if (cleared.isNotEmpty()) ignored += Ignored(document, verdict.description, cleared)
            }
            progress(pdfs.size, pdfs.size)
        } finally {
            verdicts?.let { v -> runCatching { v.save(snapshot.hashes.values.toSet()) } }
        }
        return Found(found, ignored)
    }

    private fun verdict(
        root: Path,
        document: Document,
        sha256: String?,
        verdicts: Verdicts?,
    ): Verdict {
        sha256?.let { hash -> verdicts?.get(hash)?.let { return it } }
        val inspection = PdfInspector.inspect(root.resolve(document.path))
        val verdict =
            if (inspection == null) {
                Verdict(unreadable = true)
            } else {
                Verdict(inspection.flags, inspection.describe())
            }
        if (sha256 != null) verdicts?.put(sha256, verdict)
        return verdict
    }

    private val ZONES = setOf(Location.Zone.VAULT, Location.Zone.INBOX)
    private val JSON = Json { ignoreUnknownKeys = true }
}
