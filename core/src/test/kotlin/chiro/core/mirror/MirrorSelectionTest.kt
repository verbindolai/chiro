package chiro.core.mirror

import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.Tier
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MirrorSelectionTest {
    private val policies =
        Policies(
            listOf(
                Tier("first", "First", Release.FULL, Release.FULL),
                Tier("second", "Second", Release.APPROVE, Release.APPROVE),
                Tier("last", "Last", Release.DENY, Release.DENY),
            ),
            "first",
        )
    private val area = "10-19 Travel"
    private val folder = "$area/11 Trips/11.01 Train"
    private val doc =
        Document(
            "$folder/ticket.pdf",
            null,
            Location.of(folder),
            NotesMeta(mapOf("id" to Ulid.next())),
            Document.Kind.FILE,
        )
    private val snapshot =
        VaultSnapshot(
            Path.of("."),
            listOf(doc),
            emptyMap(),
            emptyList(),
            emptyList(),
            sizes = mapOf(doc.path to 42L),
        )
    private val selection = MirrorSelection("first", listOf("10-19"))

    @Test
    fun `devices and folders follow inherited custom tiers and take the last one only where a device may`() {
        assertEquals(42L, selection.device(snapshot, policies).originalBytes)
        val changed = snapshot.copy(folderNotes = mapOf(area to FolderNote(area, mapOf("tier" to "second"))))
        assertEquals(emptyList(), selection.device(changed, policies).documents)
        val wider = MirrorSelection("second", listOf("10-19"))
        assertEquals(listOf(doc), wider.device(changed, policies).documents)
        assertEquals(emptyList(), MirrorSelection("second", listOf("20-29")).device(changed, policies).documents)
        val last = MirrorSelection("last", listOf("10-19"))
        val offline = policies.copy(tiers = policies.tiers.map { if (it.id == "last") it.copy(offline = true) else it })
        val sealed = snapshot.copy(documents = listOf(doc.copy(meta = NotesMeta(doc.meta.raw + ("tier" to "last")))))
        for (all in listOf(policies, offline)) {
            assertEquals(emptyList(), wider.device(sealed, all).documents)
            assertEquals(emptyList(), last.documents(sealed, all))
        }
        assertEquals(emptyList(), last.device(sealed, policies).documents)
        assertEquals(sealed.documents, last.device(sealed, offline).documents)
        // An encrypted document goes by the tier it is filed in on a device, and in no folder mirror.
        val encrypted =
            snapshot.copy(
                documents = listOf(doc.copy(meta = NotesMeta(doc.meta.raw + ("encrypted" to "age")))),
            )
        assertEquals(encrypted.documents, selection.device(encrypted, policies).documents)
        assertEquals(emptyList(), last.documents(encrypted, offline))
    }

    @Test
    fun `unidentified or quarantined files are unavailable and an inconsistent snapshot fails`() {
        val wider = MirrorSelection("second", listOf("10-19"))
        for (meta in listOf(
            NotesMeta(emptyMap()),
            NotesMeta(doc.meta.raw + ("flags" to listOf("injection_suspect"))),
        )) {
            val changed = snapshot.copy(documents = listOf(doc.copy(meta = meta)))
            assertEquals(DeviceSelection(emptyList(), 0, 1), wider.device(changed, policies))
            assertEquals(1, wider.documents(changed, policies).size)
        }
        assertFailsWith<IllegalStateException> {
            selection.device(
                snapshot.copy(documents = listOf(doc, doc)),
                policies,
            )
        }
        assertFailsWith<IllegalStateException> { selection.device(snapshot.copy(sizes = emptyMap()), policies) }
        for (limit in listOf("bad", null)) {
            assertFailsWith<IllegalArgumentException> {
                MirrorSelection(
                    limit,
                    listOf("10-19"),
                ).device(snapshot, policies)
            }
        }
    }
}
