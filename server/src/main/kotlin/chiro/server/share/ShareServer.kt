package chiro.server.share

import chiro.core.share.ShareFolder
import chiro.server.LogLines
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.Locale

private val log = LoggerFactory.getLogger("chiro.share")

/**
 * The share service: a program of its own, in a container of its own, and the only part of chiro
 * meant for the public internet. It hands out the encrypted files of one folder and a page that
 * opens them in the browser. It has no vault, no keys and no sign-in, and never talks to chiro.
 */
fun main() {
    Locale.setDefault(Locale.ROOT)
    val port = LogLines.port()
    val dir = Path.of(System.getenv("CHIRO_SHARE_FOLDER")?.trim()?.ifEmpty { null } ?: "/share")
    log.info("Share service on port {}, for the files in {}", port, dir)
    embeddedServer(Netty, port = port, host = "0.0.0.0") { shareModule(ShareFolder(dir)) }.start(wait = true)
}

fun Application.shareModule(folder: ShareFolder) {
    install(PublicHeaders)
    install(StatusPages) {
        // A stranger learns nothing from an error, and no link's id gets into the log.
        exception<Throwable> { call, cause ->
            log.warn("A request failed: {}", cause.javaClass.simpleName)
            call.respondText("Something went wrong. Try again.", status = HttpStatusCode.InternalServerError)
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.asset("gone.html", HttpStatusCode.NotFound) }
    }
    routing {
        get("/s/{id}") {
            if (folder.live(call.parameters["id"].orEmpty()) == null) return@get call.respond(HttpStatusCode.NotFound)
            call.asset("page.html")
        }
        get("/s/{id}/file") {
            val file = folder.live(call.parameters["id"].orEmpty()) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respond(LocalFileContent(file.toFile(), ContentType.Application.OctetStream))
        }
        for (name in listOf("page.js", "open.js", "page.css", "icon.svg")) get("/$name") { call.asset(name) }
        get("/robots.txt") { call.respondText("User-agent: *\nDisallow: /\n") }
        get("/health") { call.respondText("ok") }
    }
}

private val TYPES =
    mapOf(
        "html" to ContentType.Text.Html.withCharset(Charsets.UTF_8),
        "js" to ContentType.Text.JavaScript.withCharset(Charsets.UTF_8),
        "css" to ContentType.Text.CSS.withCharset(Charsets.UTF_8),
        "svg" to ContentType.Image.SVG,
    )

private suspend fun ApplicationCall.asset(
    name: String,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    val bytes = ShareFolder::class.java.getResourceAsStream("/chiro-share/$name")!!.use { it.readBytes() }
    respondBytes(bytes, TYPES.getValue(name.substringAfterLast('.')), status)
}

/** Nothing from elsewhere, nothing kept, nothing indexed, and no address passed on. */
private val PublicHeaders =
    createApplicationPlugin("PublicHeaders") {
        onCall { call ->
            val headers = call.response.headers
            headers.append("Content-Security-Policy", CSP)
            headers.append(HttpHeaders.CacheControl, "no-store")
            headers.append("X-Robots-Tag", "noindex, nofollow, noarchive")
            headers.append("X-Content-Type-Options", "nosniff")
            headers.append("Referrer-Policy", "no-referrer")
            headers.append("Cross-Origin-Opener-Policy", "same-origin")
            headers.append("Cross-Origin-Resource-Policy", "same-origin")
        }
    }

private const val CSP =
    "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' blob:; " +
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
