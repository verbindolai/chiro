package chiro.core.plan

import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta

// What [Proposal] checks for `encrypt` and `decrypt`, and which of them chiro adds to a plan itself.

internal fun Proposal.checkEncrypt(op: Encrypt) {
    val doc = document(op.doc) ?: return
    val zone = doc.location.zone
    when {
        client && !adding -> refuse("only chiro and you encrypt documents")
        // Said once, however many documents the plan would have encrypted.
        encryptionRefused != null -> if (encryptionRefused !in reasons) reasons += encryptionRefused
        encryption == null || policies == null -> refuse("encryption is off")
        doc.encrypted -> refuse("${doc.fileName} is encrypted already")
        zone != Location.Zone.VAULT && zone != Location.Zone.TRASH -> refuse("${notEncryptedThere(doc)}")
        else -> {
            if (notEncryptedThere(doc) != null) encryptedEarly += n to op.doc
            val after = encryptedForm(doc)
            effects +=
                Effect(
                    index,
                    op.doc,
                    "encrypt ${doc.fileName}: chiro can no longer read it",
                    doc.fileName,
                    after.fileName,
                )
            current[op.doc] = after
        }
    }
}

internal fun Proposal.checkDecrypt(op: Decrypt) {
    val doc = document(op.doc) ?: return
    when {
        // The server holds no key: only the owner's browser can hand over the plain file.
        by != "user" -> refuse("only you decrypt a document, in the browser that holds your key")
        !doc.encrypted -> refuse("${doc.fileName} is not encrypted")
        doc.meta.plainSha256 == null || !doc.fileName.endsWith(Document.AGE, ignoreCase = true) ->
            refuse("${doc.fileName} is not a file chiro encrypted")
        else -> {
            val after = plainForm(doc)
            val now = resolverNow()
            val filed = doc.location.zone == Location.Zone.VAULT
            val tierBefore = now?.takeIf { filed }?.resolve(doc)?.effective
            val tierAfter = now?.takeIf { filed }?.resolve(after)?.effective
            decrypting +=
                "operation $n decrypts ${after.fileName}: the file is plain on the server again" +
                if (tierAfter != null && tierAfter != tierBefore) ", as $tierAfter" else ""
            effects +=
                Effect(
                    index,
                    op.doc,
                    "decrypt ${doc.fileName}: the file is plain on the server again",
                    doc.fileName,
                    after.fileName,
                    tierBefore,
                    tierAfter,
                )
            current[op.doc] = after
        }
    }
}

/**
 * The `encrypt` and `decrypt` chiro adds to a plan whose operations leave the documents as
 * [current]. A plain document the plan takes into a tier that allows encryption is encrypted
 * with it, while encryption is on; an encrypted one the owner's plan takes out is decrypted
 * with it. Only what the plan itself changes: a document that was in such a tier and plain before
 * stays for the owner's own plan, and one the plan names in an `encrypt` or `decrypt` is left
 * to that.
 */
internal fun Proposal.sealing(ops: List<Op>): List<Op> {
    val now = resolverNow()
    if (policies == null || now == null || resolver == null) return emptyList()
    val named = ops.mapNotNull { (it as? Encrypt)?.doc ?: (it as? Decrypt)?.doc }.toSet()
    // On, also while chiro cannot encrypt: the `encrypt` it adds then refuses the plan, with the reason.
    val expected = encryption != null || encryptionRefused != null
    val added = mutableListOf<Op>()
    for ((id, end) in current) {
        if (id in named || end.location.zone != Location.Zone.VAULT) continue
        val start = byId[id]?.takeIf { it.location.zone == Location.Zone.VAULT }
        val asked = policies.encrypts(now.resolve(end).wanted)
        if (!end.encrypted) {
            val was = start != null && !start.encrypted && policies.encrypts(resolver.resolve(start).wanted)
            if (expected && asked && !was) added += Encrypt(id)
        } else if (!asked && by == "user") {
            val was = start != null && start.encrypted && !policies.encrypts(resolver.resolve(start).wanted)
            if (!was) added += Decrypt(id)
        }
    }
    // An earlier file of a document (the scan OCR replaced) waits in the trash and holds the same
    // pages: it is encrypted with the document, and decrypted with it.
    val encrypts = (ops + added).mapNotNull { (it as? Encrypt)?.doc }.toSet()
    val decrypts = (ops + added).mapNotNull { (it as? Decrypt)?.doc }.toSet()
    for ((id, there) in byId.toSortedMap()) {
        val entry = current[id] ?: there
        if (id in named || entry.location.zone != Location.Zone.TRASH) continue
        val of = entry.meta.raw[NotesMeta.REPLACED_BY]?.toString() ?: continue
        if (of in encrypts && !entry.encrypted && expected) added += Encrypt(id)
        if (of in decrypts && entry.encrypted && by == "user") added += Decrypt(id)
    }
    return added
}
