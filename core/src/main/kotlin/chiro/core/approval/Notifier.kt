package chiro.core.approval

import chiro.core.config.Environment
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Tells you that a client waits for your approval. */
fun interface Notifier {
    /** [link] opens the approval page for this one request; it pairs nothing. Never throws. */
    fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    )

    /** A test that the pushes reach you (`chiro approvals test-push`); true when the server took it. */
    fun test(instance: String): Boolean = false

    /**
     * Something of chiro's own that needs you: a backup failed, is overdue or works again,
     * a check failed, a mirror paused. [message] names no document and
     * no path; [urgent] raises the push's priority. Never throws.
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
        plan: chiro.core.plan.Plan,
        clientName: String,
    ) = Unit

    companion object {
        /** The ntfy topic's access token: in the environment, or set in the web app. */
        const val TOKEN = "CHIRO_NTFY_TOKEN"

        /**
         * ntfy (https://ntfy.sh, or your own server) when `CHIRO_NTFY_URL` names a topic URL (or the `ntfy` companion
         * runs), with `CHIRO_NTFY_TOKEN` as its access token if the topic needs one; null otherwise. The
         * token comes from [secrets], read again for every push, so one set in the web app counts at once;
         * by default from [env] alone. With `CHIRO_PUBLIC_URL` a push shows chiro's icon and opens chiro. A token variable that cannot be read means no pushes, said in [log].
         */
        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            log: (String) -> Unit = {},
            secrets: (() -> Environment)? = null,
        ): Notifier? {
            val e = Environment.of(env)
            val url = e["CHIRO_NTFY_URL"] ?: return null
            val tokens = secrets ?: { e }
            tokens().problems[TOKEN]?.let {
                log("Pushes: off: $it")
                return null
            }
            // An instance with a name of its own has its own icon, on the phone's home screen and here.
            val icon = if (e["CHIRO_APP_NAME"] == null) "icon-192.png" else "icon-named-192.png"
            return NtfyNotifier(url, { tokens()[TOKEN] }, e["CHIRO_PUBLIC_URL"], icon, log)
        }
    }
}

/**
 * A push through ntfy. It says which client waits and why, never which document: no title, no
 * type, no text, so a public ntfy server learns nothing of the archive. The link carries a
 * one-time key; ntfy keeps messages for hours, so the key expires with the request.
 */
class NtfyNotifier(
    private val topicUrl: String,
    /** The topic's access token, asked for every push; null for a topic that needs none. */
    private val tokenOf: () -> String? = { null },
    /** Where the phone reaches chiro (`CHIRO_PUBLIC_URL`): pushes open it, and show its icon. */
    publicUrl: String? = null,
    /** The icon's file in the web app. A PNG: ntfy takes no SVG. */
    icon: String = "icon-192.png",
    private val log: (String) -> Unit = {},
) : Notifier {
    constructor(topicUrl: String, token: String?, log: (String) -> Unit = {}) : this(topicUrl, { token }, log = log)

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** chiro's address; null when it is no web address: ntfy refuses a whole push over a bad icon address. */
    private val base =
        publicUrl?.trim()?.trimEnd('/')?.takeIf { url ->
            val uri = runCatching { URI(url) }.getOrNull()
            uri?.scheme?.lowercase() in setOf("http", "https") && uri?.host != null && url.all { it.code in 33..126 }
        }

    /** The phone fetches it from chiro itself, without signing in; when it cannot, the push comes without. */
    private val iconUrl = base?.let { "$it/$icon" }

    override fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    ) {
        val why =
            when {
                request.reasons.any { it.startsWith("bulk brake") } -> "has read a lot this hour"
                // Values in clear: how many, never which.
                request.reveal ->
                    "asks to see ${request.placeholders?.size ?: 0} redacted value(s) in clear, " +
                        "from a document at tier ${request.tier}"
                // Tier ids are the vault's own words: no article in front of one fits them all.
                else -> "asks for a document at tier ${request.tier}"
            }
        push(
            title = "chiro: approval waiting",
            message = "${ascii(request.clientName)} $why. Tap to see exactly what it would get.",
            tag = "lock",
            priority = "high",
            click = link,
        )?.let { log("Approvals: $it; the request waits in chiro approvals list") }
    }

    override fun planProposed(
        plan: chiro.core.plan.Plan,
        clientName: String,
    ) {
        val review = if (base == null) "Review: chiro plans" else "Tap to review."
        push(
            title = "chiro: plan to review",
            message = "${ascii(clientName)} proposes ${plan.ops.size} change(s). $review",
            tag = "pencil",
            click = base?.let { "$it/plans" },
        )?.let { log("Plans: $it") }
    }

    override fun test(instance: String): Boolean {
        val problem =
            push(
                title = "chiro: test push",
                message = "Pushes from ${ascii(instance)} reach you.",
                tag = "white_check_mark",
                click = base,
            )
        problem?.let(log)
        return problem == null
    }

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) {
        push(
            title = ascii(title),
            message = message,
            tag = if (urgent) "warning" else "information_source",
            priority = if (urgent) "high" else "default",
            click = base,
        )?.let(log)
    }

    /** Sends one push; null when ntfy took it, else what went wrong. */
    private fun push(
        title: String,
        message: String,
        tag: String,
        priority: String = "default",
        click: String? = null,
    ): String? {
        val builder =
            HttpRequest
                .newBuilder(URI.create(topicUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Title", title)
                .header("Priority", priority)
                .header("Tags", tag)
                .POST(HttpRequest.BodyPublishers.ofString(message))
        click?.let { builder.header("Click", it) }
        iconUrl?.let { builder.header("Icon", it) }
        tokenOf()?.let { builder.header("Authorization", "Bearer $it") }
        return try {
            val status = http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status in 200..299) null else "ntfy answered HTTP $status"
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            "ntfy not reachable (${e.javaClass.simpleName})"
        }
    }

    /** ntfy's headers are ASCII; a client's name may not be. */
    private fun ascii(s: String) = s.filter { it.code in 32..126 }.take(60)
}
