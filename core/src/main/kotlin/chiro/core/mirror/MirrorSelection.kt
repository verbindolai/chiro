package chiro.core.mirror

import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultSnapshot

/** Membership is independent of how a destination stores a document or its notes. */
class MirrorSelection(
    private val tierLimit: String?,
    private val areas: List<String>?,
) {
    fun takesArea(path: String): Boolean {
        val wanted = areas ?: return true
        val area = path.substringBefore('/')
        return wanted.any { area == it || area.startsWith("$it ") }
    }

    fun takesTier(
        policies: Policies,
        tier: String,
    ): Boolean {
        val limit = tierLimit?.let { policies.rank(it) }?.takeIf { it >= 0 } ?: return false
        return policies.rank(tier) in 0..limit && tier != policies.serverOnly
    }

    internal fun documents(
        snapshot: VaultSnapshot,
        policies: Policies,
    ): List<Document> {
        val resolver = TierResolver(policies, snapshot.folderNotes)
        return snapshot.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                takesArea(it.path) &&
                takesTier(policies, resolver.resolve(it).effective)
        }
    }

    /**
     * A device must be able to identify a document even after it moves. Never guess on a broken scan.
     * Of the tiers up to the limit it gets those that allow offline copies and that its owner
     * confirmed for it ([confirmed]; null: every one): a tier allowed again waits for that. An
     * encrypted document goes by the tier it is filed in; the device gets the encrypted file.
     */
    fun device(
        snapshot: VaultSnapshot,
        policies: Policies,
        confirmed: List<String>? = null,
    ): DeviceSelection {
        require(!areas.isNullOrEmpty() && tierLimit != null && policies.isKnown(tierLimit))
        check(snapshot.problems.none { it.code in inconsistent })
        val ids = snapshot.documents.mapNotNull { it.meta.id }
        check(ids.distinct().size == ids.size)
        check(snapshot.folderNotes.values.none { it.tier?.let(policies::isKnown) == false })
        check(snapshot.documents.none { it.meta.tier?.let(policies::isKnown) == false })
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val candidates =
            snapshot.documents.filter {
                val tier = resolver.resolve(it).wanted
                it.location.zone == Location.Zone.VAULT &&
                    takesArea(it.path) &&
                    policies.rank(tier) in 0..policies.rank(tierLimit) &&
                    policies.offline(tier) &&
                    (confirmed == null || tier in confirmed)
            }
        val eligible =
            candidates.filter {
                it.location.id != null &&
                    Ulid.PATTERN.matches(it.meta.id.orEmpty()) &&
                    it.meta.flags.isEmpty() &&
                    it.path !in snapshot.rot
            }
        val bytes = eligible.sumOf { checkNotNull(snapshot.sizes[it.path]) }
        return DeviceSelection(eligible, bytes, candidates.size - eligible.size)
    }

    private companion object {
        val inconsistent =
            setOf(
                Problem.Code.BAD_FRONTMATTER,
                Problem.Code.LOST_FOLDER_NOTE,
                Problem.Code.DUPLICATE_ID,
                Problem.Code.UNKNOWN_TIER,
                Problem.Code.FILE_MISMATCH,
                Problem.Code.HASH_MISMATCH,
                Problem.Code.FLAGS_MISSING,
                Problem.Code.SCHEMA_VIOLATION,
            )
    }
}

data class DeviceSelection(
    val documents: List<Document>,
    val originalBytes: Long,
    val unavailable: Int,
)
