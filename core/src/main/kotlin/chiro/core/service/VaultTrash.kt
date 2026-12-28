package chiro.core.service

import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.TrashedFolderNote
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import kotlin.io.path.isDirectory

/** A document in the trash, and when the daily purge deletes it. */
data class TrashEntry(
    val document: Document,
    /** The first day it may be purged; null when the entry lacks `trashed_at` or `trashed_from`. */
    val purgeOn: LocalDate?,
    /** Held: no purge deletes it, however old. */
    val held: Boolean,
) {
    fun due(today: LocalDate) = purgeOn != null && !held && !today.isBefore(purgeOn)
}

/**
 * A folder note in the trash: the first day the purge may take it, null without a
 * `trashed_at`; whether it is held; and how many documents trashed from its folder are still in
 * the trash, which keep it there.
 */
data class TrashedFolderEntry(
    val note: TrashedFolderNote,
    val purgeOn: LocalDate?,
    val held: Boolean,
    val documents: Int,
) {
    fun due(today: LocalDate) = documents == 0 && purgeOn != null && !held && !today.isBefore(purgeOn)
}

/** The trash of [vault]: what is in it, when its days are over, and deleting it. Days are those of [zone]. */
internal class VaultTrash(
    private val vault: Path,
    private val zone: ZoneId,
) {
    /** Every document in the trash of [current], with its purge day. */
    fun documents(
        current: VaultSnapshot,
        today: LocalDate,
    ): List<TrashEntry> {
        val policies = Policies.of(current)
        // A folder that is gone still counts by the note it left in the trash.
        val notes = current.folderNotesWithTrashed()
        val resolver = policies?.let { TierResolver(it, notes, today) }
        return current.documents
            .filter { it.location.zone == Location.Zone.TRASH }
            .sortedBy { it.path }
            .map { document ->
                val at = document.meta.trashedAt
                val from = document.meta.trashedFrom
                val home = from?.let { Location.of(it) }
                val days =
                    home?.chain?.reversed()?.firstNotNullOfOrNull { notes[it]?.trashRetentionDays }
                        ?: policies?.trashRetentionDays
                val purgeOn =
                    if (at != null && days != null && home != null) {
                        LocalDate.ofInstant(at, zone).plusDays(days.toLong())
                    } else {
                        null
                    }
                val held = home != null && resolver?.resolve(document.copy(location = home))?.held == true
                TrashEntry(document, purgeOn, held)
            }
    }

    /** The folder notes in the trash of [current], with their purge day. */
    fun folders(
        current: VaultSnapshot,
        today: LocalDate,
    ): List<TrashedFolderEntry> {
        val policies = Policies.of(current)
        val notes = current.folderNotesWithTrashed()
        val trashed = current.documents.filter { it.location.zone == Location.Zone.TRASH }
        return current.trashedFolderNotes.sortedBy { it.path }.map { entry ->
            // Its own settings count for it, as for a document trashed from that folder.
            val chain = Location.of(entry.folder).chain
            val own = chain.associateWith { notes[it] } + (entry.folder to entry.note)
            val days =
                chain.reversed().firstNotNullOfOrNull { own[it]?.trashRetentionDays } ?: policies?.trashRetentionDays
            val purgeOn =
                entry.trashedAt?.let { at ->
                    days?.let { LocalDate.ofInstant(at, zone).plusDays(it.toLong()) }
                }
            val held = chain.any { own[it]?.hold?.activeOn(today) == true }
            TrashedFolderEntry(
                entry,
                purgeOn,
                held,
                trashed.count { d ->
                    d.meta.trashedFrom
                        ?.trim('/')
                        ?.let { it == entry.folder || it.startsWith("${entry.folder}/") } ==
                        true
                },
            )
        }
    }

    /** Deletes what [VaultService.purgeTrash] says, and gives the events to journal. */
    fun purge(
        current: VaultSnapshot,
        today: LocalDate,
        by: String,
        everything: Boolean,
        only: Set<String>?,
    ): List<JournalEvent> {
        val purged = purgeDocuments(current, today, by, everything, only)
        // Folder notes last: once nothing trashed from their folder is left, when due or emptied.
        return if (only != null) purged else purged + purgeFolders(current, today, by, everything, purged)
    }

    private fun purgeDocuments(
        current: VaultSnapshot,
        today: LocalDate,
        by: String,
        everything: Boolean,
        only: Set<String>?,
    ): List<JournalEvent> {
        val purged = mutableListOf<JournalEvent>()
        for (entry in documents(current, today)) {
            if (only != null && entry.document.meta.id !in only) continue
            if (entry.held || !(everything || only != null || entry.due(today))) continue
            val document = entry.document
            // The document's own files, then its entry folder once that is empty: never more.
            listOfNotNull(document.path, document.notesPath).forEach { Files.deleteIfExists(vault.resolve(it)) }
            val folder = vault.resolve(document.location.folder)
            if (document.location.folder != ".trash" && Files.isDirectory(folder)) {
                Files.list(folder).use { if (it.findAny().isEmpty) Files.delete(folder) }
            }
            purged +=
                JournalEvent(
                    type = JournalEvent.DOCUMENT_PURGED,
                    by = by,
                    doc = document.meta.id,
                    path = document.path,
                )
        }
        return purged
    }

    /** Deletes the folder notes nothing in the trash needs any more, after the documents [purgedDocuments] went. */
    private fun purgeFolders(
        current: VaultSnapshot,
        today: LocalDate,
        by: String,
        everything: Boolean,
        purgedDocuments: List<JournalEvent>,
    ): List<JournalEvent> {
        val left =
            documents(current, today)
                .filter { e -> purgedDocuments.none { it.doc == e.document.meta.id && it.path == e.document.path } }
                .mapNotNull {
                    it.document.meta.trashedFrom
                        ?.trim('/')
                }.toSet()
        val purged = mutableListOf<JournalEvent>()
        for (entry in folders(current, today)) {
            val folder = entry.note.folder
            if (entry.held || left.any { it == folder || it.startsWith("$folder/") }) continue
            if (!everything && (entry.purgeOn == null || today.isBefore(entry.purgeOn))) continue
            val file = vault.resolve(entry.note.path)
            Files.deleteIfExists(file)
            Files.list(file.parent).use { if (it.findAny().isEmpty) Files.delete(file.parent) }
            purged +=
                JournalEvent(
                    type = JournalEvent.FOLDER_PURGED,
                    by = by,
                    path = entry.note.path,
                    from = entry.note.folder,
                )
        }
        return purged
    }
}
