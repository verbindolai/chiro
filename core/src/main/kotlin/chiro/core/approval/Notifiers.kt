package chiro.core.approval

import chiro.core.plan.Plan

/** Every way a push takes, as one: each gets all of them, and none waits for another's failure. */
class Notifiers(
    private val all: List<Notifier>,
) : Notifier {
    override fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    ) = all.forEach { it.approvalWaiting(request, link) }

    override fun test(instance: String): Boolean = all.map { it.test(instance) }.any { it }

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) = all.forEach { it.notice(title, message, urgent) }

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
        page: String,
    ) = all.forEach { it.notice(title, message, urgent, page) }

    override fun planProposed(
        plan: Plan,
        clientName: String,
    ) = all.forEach { it.planProposed(plan, clientName) }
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
