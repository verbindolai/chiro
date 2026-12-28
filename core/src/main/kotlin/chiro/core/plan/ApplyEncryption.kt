package chiro.core.plan

import chiro.core.encryption.AgeFile
import chiro.core.encryption.Traces
import chiro.core.journal.JournalEvent
import chiro.core.ocr.OcrText
import chiro.core.util.DurableFile
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

// How [ApplyRun] encrypts a document and puts a decrypted one back.

internal fun ApplyRun.applyEncrypt(op: Encrypt): List<Op> {
    val doc = docs.getValue(op.doc)
    val encrypted = encryptFiles(doc)
    docs[op.doc] = encrypted
    event(JournalEvent.DOCUMENT_ENCRYPTED, op.doc, from = doc.path, to = encrypted.path, sha256 = encrypted.meta.sha256)
    return listOf(Decrypt(op.doc))
}

internal fun ApplyRun.applyDecrypt(op: Decrypt): List<Op> {
    val doc = docs.getValue(op.doc)
    val plain = decryptFiles(doc)
    docs[op.doc] = plain
    event(JournalEvent.DOCUMENT_DECRYPTED, op.doc, from = doc.path, to = plain.path, sha256 = plain.meta.sha256)
    return listOf(Encrypt(op.doc))
}

/**
 * Encrypts [doc]'s file to the vault's public key and gives it the notes file of an encrypted
 * document: `file` and the embed name `<name>.age`, `sha256` is the encrypted file's,
 * `plain_sha256` the hash it had, and the text chiro read from it (`## Extracted text`, `ocr`)
 * goes. A Markdown document gets a notes file with its frontmatter. The plain file waits in
 * `.chiro/` until every operation of the plan went through, then it is deleted, with what the
 * cache held of its content.
 */
private fun ApplyRun.encryptFiles(doc: Document): Document {
    encryptionRefused?.let { throw PlanRejected(listOf(it)) }
    val settings = encryption ?: throw PlanRejected(listOf("encryption is off; ${doc.fileName} stays as it is"))
    if (doc.encrypted) throw PlanRejected(listOf("${doc.fileName} is encrypted already"))
    val id = doc.meta.id ?: error("${doc.path} has no id")
    val after = encryptedForm(doc)
    val source = root.resolve(doc.path)
    val target = root.resolve(after.path)
    val notes = root.resolve(after.notesPath!!)
    if (target.exists() || notes.exists()) {
        throw PlanRejected(listOf("${after.fileName} exists already; plan again"))
    }
    val plain = VaultScanner.sha256(source)
    // Found while the file can still be read: some of it is kept by the hash of its text.
    val traces = Traces.of(root, doc, plain, sentTexts)
    val held = root.resolve(PlanEngine.ENCRYPT_STAGING).resolve(plan.id).resolve(id)
    var oldNotesText: Pair<Path, String>? = null
    var aside = false
    // One step back, in this order: the plain file first. Should it not come back, the step
    // stops there and the document stays encrypted and whole; nothing of it is deleted.
    rollback.addLast {
        if (aside) held.moveTo(source)
        oldNotesText?.let { (file, text) -> file.writeText(text) }
        notes.deleteIfExists()
        target.deleteIfExists()
        emptied(held)
    }
    AgeFile.encrypt(source, target, settings.recipient)

    val name = after.fileName
    val oldNotes =
        if (doc.kind == Document.Kind.FILE) {
            root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
        } else {
            null
        }
    val oldText = oldNotes?.readText()
    val data = LinkedHashMap(Frontmatter.parse(oldText ?: source.readText())?.data ?: emptyMap())
    data["file"] = name
    data["sha256"] = VaultScanner.sha256(target)
    data[NotesMeta.ENCRYPTED] = NotesMeta.ENCRYPTED_AGE
    data[NotesMeta.PLAIN_SHA256] = plain
    data.remove("ocr")
    val text =
        if (oldText == null) {
            FrontmatterWriter.write("", data) + "![[$name]]\n\n## Notes\n"
        } else {
            FrontmatterWriter.write(OcrText.remove(oldText), data).replace("![[${doc.fileName}]]", "![[$name]]")
        }
    // On the disk before the plain file and its notes go: a power cut must not leave the encrypted
    // file with an empty notes file and nothing to write it from. The folder's names go with it,
    // the encrypted file's too.
    DurableFile.create(notes, text)
    if (oldNotes != null && oldText != null) {
        Files.delete(oldNotes)
        oldNotesText = oldNotes to oldText
    }
    held.parent.createDirectories()
    source.moveTo(held)
    aside = true
    afterApply += {
        held.deleteIfExists()
        emptied(held)
        traces.remove()
    }
    return after.copy(meta = NotesMeta(data))
}

/** Removes the plan's folder that held [held], then chiro's working folder itself, once nothing waits in them. */
private fun ApplyRun.emptied(held: Path) {
    runCatching {
        generateSequence(held.parent) { it.parent }
            .take(2)
            .takeWhile { it.isDirectory() && it.listDirectoryEntries().isEmpty() }
            .forEach { Files.delete(it) }
    }
}

/**
 * Puts the plain file of [doc] back in place of the encrypted one. The server cannot decrypt:
 * the owner's browser did, and left the file in `.chiro/decrypt/<plan>/<document>`. It is
 * taken only when its SHA-256 is the `plain_sha256` the notes file kept, so nothing but the
 * document's own bytes comes back under its name. A Markdown document gets its frontmatter
 * back as the notes file has it now, and what was written under `## Notes` meanwhile.
 */
private fun ApplyRun.decryptFiles(doc: Document): Document {
    val id = doc.meta.id ?: error("${doc.path} has no id")
    val expected = doc.meta.plainSha256
    val staged = root.resolve(PlanEngine.DECRYPT_STAGING).resolve(plan.id).resolve(id)
    if (!doc.encrypted || expected == null) {
        throw PlanRejected(listOf("${doc.fileName} is not a file chiro encrypted"))
    }
    if (!staged.isRegularFile() || VaultScanner.sha256(staged) != expected) {
        throw PlanRejected(
            listOf(
                "${doc.fileName} is encrypted and the server has no key for it: apply this plan in the web " +
                    "app, where your passkey or recovery key decrypts it",
            ),
        )
    }
    val after = plainForm(doc)
    val target = root.resolve(after.path)
    val oldNotes = root.resolve(doc.notesPath ?: error("${doc.path} has no notes file"))
    val notes = root.resolve(after.notesPath!!)
    if (target.exists() || notes.exists()) {
        throw PlanRejected(listOf("${after.fileName} exists already; plan again"))
    }
    val oldText = oldNotes.readText()
    val fm = Frontmatter.parse(oldText)
    val data = LinkedHashMap(fm?.data ?: emptyMap())
    NotesMeta.ENCRYPTION_KEYS.forEach { data.remove(it) }
    val markdown = after.kind == Document.Kind.MARKDOWN
    val cipher = root.resolve(doc.path)
    val gone = staged.resolveSibling("$id${Document.AGE}")
    var notesGone = false
    var aside = false
    var placed = false
    // One step back, in this order: the encrypted file first. Should it not come back, the
    // step stops there and the document stays decrypted and whole; nothing of it is deleted.
    rollback.addLast {
        if (aside) gone.moveTo(cipher)
        if (notesGone) oldNotes.writeText(oldText)
        if (markdown) {
            target.deleteIfExists()
        } else {
            notes.deleteIfExists()
            if (placed) target.moveTo(staged)
        }
    }
    if (markdown) {
        data.remove("file")
        data.remove("sha256")
        val plain = staged.readText()
        val body = Frontmatter.parse(plain)?.body ?: plain
        val own = notesSection(fm?.body ?: "").trim()
        val added = if (own.isEmpty()) "" else (if (body.endsWith("\n")) "" else "\n") + "\n## Notes\n$own\n"
        DurableFile.create(target, FrontmatterWriter.write("", data) + body + added)
    } else {
        staged.moveTo(target)
        placed = true
        // On the disk before the encrypted file goes: the server cannot make these bytes again.
        DurableFile.settle(target)
        data["file"] = after.fileName
        data["sha256"] = expected
        val text = FrontmatterWriter.write(oldText, data).replace("![[${doc.fileName}]]", "![[${after.fileName}]]")
        DurableFile.create(notes, text)
    }
    Files.delete(oldNotes)
    notesGone = true
    // The encrypted file waits beside the staged one until the plan is through.
    cipher.moveTo(gone)
    aside = true
    afterApply += {
        gone.deleteIfExists()
        staged.deleteIfExists()
    }
    return after.copy(meta = NotesMeta(data))
}
