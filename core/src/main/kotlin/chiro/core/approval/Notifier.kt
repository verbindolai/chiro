package chiro.core.approval

import chiro.core.plan.Plan

/** Tells you that a client waits for your approval, and what else needs you. */
fun interface Notifier {
    /** [link] opens the approval page for this one request; it pairs nothing. Never throws. */
    fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    )

    /**
     * Something of chiro's own that needs you: a backup failed, is overdue or works again,
     * a check failed, a mirror paused, the trash is about to be purged. [message] names no
     * document and no path; [urgent] raises the push's priority. Never throws.
     */
    fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) = Unit

    /** As above, with the web app's [page] that shows more of it, for a push that can open one. */
    fun notice(
        title: String,
        message: String,
        urgent: Boolean,
        page: String,
    ) = notice(title, message, urgent)

    /** A client proposed [plan]; you review it with `chiro plans`. Never throws. */
    fun planProposed(
        plan: Plan,
        clientName: String,
    ) = Unit
}

/** What a request asks for, after its client's name: never which document, and never which values. */
internal val ApprovalRequest.why: String
    get() =
        when {
            reasons.any { it.startsWith("bulk brake") } -> "has read a lot this hour"
            reveal ->
                "asks to see ${placeholders?.size ?: 0} redacted value(s) in clear, from a document at tier $tier"
            // Tier ids are the vault's own words: no article in front of one fits them all.
            else -> "asks for a document at tier $tier"
        }
