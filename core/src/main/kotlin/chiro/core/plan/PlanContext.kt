package chiro.core.plan

import chiro.core.encryption.Encryption
import chiro.core.encryption.SentTexts
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import kotlin.io.path.exists
import kotlin.io.path.readText

/** The vault a [PlanEngine] works on, as it was read, and what both sides of a plan ask of it. */
internal class PlanContext(
    val root: Path,
    val snapshot: VaultSnapshot,
    val policies: Policies?,
    val clock: Clock,
    val zone: ZoneId,
    val encryption: Encryption?,
    /** Why chiro encrypts nothing though encryption is on; see [PlanEngine]. */
    val encryptionRefused: String?,
) {
    val resolver =
        policies?.let {
            TierResolver(it, snapshot.folderNotes, today())
        }
    val byId: Map<String, Document> = snapshot.documents.mapNotNull { d -> d.meta.id?.let { it to d } }.toMap()

    /** The tiers of what lies in the trash: a folder that is gone still counts by the note it left there. */
    val gone =
        policies?.let {
            TierResolver(it, snapshot.folderNotesWithTrashed(), today())
        }

    /** The texts a model was sent, by the documents they may hold text of: read when a plan first encrypts. */
    val sentTexts =
        SentTexts(
            root,
            snapshot.systemFiles
                .firstOrNull { it.endsWith("/policies.yaml") }
                ?.let { root.resolve(it.substringBeforeLast('/')).resolve("audit") },
        )

    /** The areas, categories and ID folders on disk, by their number. */
    val folders = PlanFolders(root, snapshot, byId, clock)

    fun today(): LocalDate = LocalDate.ofInstant(clock.instant(), zone)

    fun hashOrAbsent(path: String): String =
        root.resolve(path).let {
            if (it.exists()) VaultScanner.sha256(it) else PlanEngine.ABSENT
        }

    /** The frontmatter of the file at vault-relative [path]; null when it has none or cannot be read. */
    fun frontmatterAt(path: String): Map<String, Any?>? =
        runCatching { Frontmatter.parse(root.resolve(path).readText())?.data }.getOrNull()

    fun looser(
        a: String,
        b: String,
    ) = policies != null && policies.rank(a) < policies.rank(b)
}
