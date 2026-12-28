package chiro.core.plan

import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

// What [Proposal] checks for the operations on a document that chiro has already.

/** A SHA-256 as the notes file writes it: 64 lower-case hex digits. */
private val SHA256 = Regex("[0-9a-f]{64}")

internal fun Proposal.checkMove(op: Move) {
    val doc = document(op.doc) ?: return
    val folder = op.to.trim('/')
    val target = Location.of(folder)
    when {
        doc.location.zone == Location.Zone.TRASH -> refuse("${doc.fileName} is in the trash; restore it first")
        // An ID folder, or back into the inbox (undoing a filing).
        !isFilingTarget(target) -> refuse("\"$folder\" is not an ID folder")
        !folderThere(folder) -> refuse("\"$folder\" does not exist")
        else -> {
            val moved = relocate(doc, folder, doc.fileName)
            val (before1, after1) = tierChange(doc, moved)
            if (before1 != null && after1 != null && context.looser(after1, before1)) {
                if (client) {
                    refuse("moving ${doc.fileName} to $folder loosens its tier from $before1 to $after1")
                } else {
                    risks += "operation $n loosens the tier of ${doc.fileName} from $before1 to $after1"
                }
            }
            effects +=
                Effect(
                    index,
                    op.doc,
                    "move ${doc.fileName}",
                    doc.location.folder,
                    folder,
                    before1,
                    after1,
                )
            current[op.doc] = moved
        }
    }
}

internal fun Proposal.checkRename(op: Rename) {
    val doc = document(op.doc) ?: return
    // An encrypted file keeps its `.age`: the name asked for is the document's own.
    val name = nameFor(doc, op.name)
    val problem = nameProblem(if (doc.encrypted) Document.plainName(name) else name, doc.plainName)
    if (problem != null) {
        refuse(problem)
    } else {
        effects += Effect(index, op.doc, "rename", doc.fileName, name)
        current[op.doc] = relocate(doc, doc.location.folder, name)
    }
}

internal fun Proposal.checkSetMetadata(op: SetMetadata) {
    val doc = document(op.doc) ?: return
    val forbidden =
        (op.set.keys + op.unset).filter { it in PlanEngine.IDENTITY_KEYS || (client && PlanEngine.isInboxKey(it)) }
    if (forbidden.isNotEmpty()) {
        refuse("${forbidden.joinToString()} cannot be set by a plan")
    }
    val newTier = op.set["tier"]?.toYamlValue()?.toString()
    if (newTier != null && policies?.isKnown(newTier) == false) {
        refuse("unknown tier \"$newTier\"")
    }
    val (before1, after1) =
        if (newTier != null) {
            tierChange(doc, doc.copy(meta = NotesMeta(doc.meta.raw + ("tier" to newTier))))
        } else {
            null to null
        }
    if (client && "tier" in op.unset) {
        refuse("a client may tighten a tier, never remove one")
    }
    checkFlags(op, doc)
    // Against the document's own tier, and against its effective one: a `tier` more open
    // than the folder's has no effect, but a client writing one is still loosening.
    if (client &&
        newTier != null &&
        policies != null &&
        (
            (doc.meta.tier != null && context.looser(newTier, doc.meta.tier!!)) ||
                (before1 != null && context.looser(newTier, before1))
        )
    ) {
        refuse("a client may tighten a tier, never loosen it")
    }
    val changed = (op.set.keys + op.unset).joinToString()
    effects +=
        Effect(
            index,
            op.doc,
            "set $changed on ${doc.fileName}",
            tierBefore = before1,
            tierAfter = after1,
        )
    // What it sets counts for what follows: a tier that takes the document into the last one.
    val raw = doc.meta.raw + op.set.mapValues { it.value.toYamlValue() } - op.unset.toSet()
    current[op.doc] = doc.copy(meta = NotesMeta(raw))
}

/** Who may set which flags, and who may say that a document is no attack. */
private fun Proposal.checkFlags(
    op: SetMetadata,
    doc: Document,
) {
    val touched = op.set.keys + op.unset
    // Flags come from chiro's checks and from you; injection_suspect tightens the tier.
    if (client && "flags" in touched && !addsMirrorFlag(op, doc)) refuse("a client cannot set or remove flags")
    // That a document is no attack is your decision alone, never a check's or a client's.
    for (key in Flags.CLEARED_KEYS.filter { it in touched }) {
        if (by != "user") refuse("only you decide that a document is no attack ($key)")
        op.set[key]?.let { value ->
            val hex = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (hex == null || !SHA256.matches(hex)) refuse("$key is the SHA-256 of the document's bytes")
        }
    }
}

/** A mirror's plan carries the check of a device's text: it may add `injection_suspect`, nothing else. */
private fun Proposal.addsMirrorFlag(
    op: SetMetadata,
    doc: Document,
): Boolean {
    if (!by.startsWith("mirror:") || "flags" in op.unset) return false
    val flags = (op.set["flags"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content } ?: return false
    return flags.toSet() - doc.meta.flags.toSet() == setOf(Flags.INJECTION_SUSPECT) && flags.containsAll(doc.meta.flags)
}

internal fun Proposal.checkTrash(op: Trash) {
    val doc = document(op.doc) ?: return
    if (doc.location.zone == Location.Zone.TRASH) {
        refuse("${doc.fileName} is already in the trash")
    } else {
        val held = resolver?.resolve(doc)?.held == true
        if (held && client) {
            refuse("${doc.fileName} is held and cannot be trashed by a client")
        }
        if (held && !client) risks += "operation $n trashes ${doc.fileName}, which is held"
        effects +=
            Effect(index, op.doc, "move ${doc.fileName} to the trash", doc.location.folder, ".trash")
        current[op.doc] = relocate(doc, ".trash/${context.today()}_${op.doc}", doc.fileName)
    }
}

internal fun Proposal.checkRestore(op: Restore) {
    val doc = document(op.doc) ?: return
    val from = doc.meta.trashedFrom?.trim('/')
    val target = (op.to ?: from)?.trim('/')
    val place = target?.let { Location.of(it) }
    when {
        doc.location.zone != Location.Zone.TRASH || from == null || target == null || place == null ->
            refuse("${doc.fileName} is not in the trash")
        op.to != null && (place.zone != Location.Zone.VAULT || place.id == null) ->
            refuse("\"$target\" is not an ID folder")
        // An ID folder that is gone comes back first, in the same plan (see prepare); a
        // plain folder inside it is made again, as before.
        place.zone == Location.Zone.VAULT && place.id != null && !folderThere(idFolderOf(target)) ->
            refuse(
                "${folderName(from)}, where ${doc.fileName} came from, is gone, and no " +
                    "category has the number ${"%02d".format(place.id.category)} now",
            )
        else -> {
            val moved = relocate(doc, target, doc.fileName)
            // Not back where it was, or its folder comes back: the tier it left with, and the one it gets.
            val (tierBefore, tierAfter) =
                if (target != from || idFolderOf(target) in createdFolders) {
                    restoreTiers(doc, from, moved)
                } else {
                    null to null
                }
            if (tierBefore != null && tierAfter != null && context.looser(tierAfter, tierBefore)) {
                risks += "operation $n restores ${doc.fileName} as $tierAfter; it was $tierBefore"
            }
            val elsewhere = " to ${folderName(target)} (it came from ${folderName(from)})"
            val summary = "restore ${doc.fileName}" + if (target != from) elsewhere else ""
            effects += Effect(index, op.doc, summary, ".trash", target, tierBefore, tierAfter)
            current[op.doc] = moved
        }
    }
}

internal fun Proposal.checkCreateNote(op: CreateNote) {
    val target = Location.of(op.folder.trim('/'))
    if (target.zone != Location.Zone.VAULT || target.id == null) {
        refuse("\"${op.folder}\" is not an ID folder")
    }
    if (op.title.isBlank()) refuse("a note needs a title")
    effects += Effect(index, op.id, "create note \"${op.title}\"", to = op.folder)
    if (op.id != null && target.zone == Location.Zone.VAULT && target.id != null) {
        val path = "${op.folder.trim('/')}/${sanitize("${context.today()} ${op.title}")}.md"
        val meta = NotesMeta(mapOf("id" to op.id, "title" to op.title))
        current[op.id] = Document(path, path, target, meta, Document.Kind.MARKDOWN)
    }
}

internal fun Proposal.checkEditNote(op: EditNote) {
    val doc = document(op.doc) ?: return
    // A client edits only notes it can read in full; the gateway checks that.
    effects += Effect(index, op.doc, "edit the notes of ${doc.fileName}")
}
