package chiro.server.web

import io.ktor.http.ContentType
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The web app's files as the image carries them; none in a build without the web app. */
private fun webFile(name: String): ByteArray? =
    object {}.javaClass.getResourceAsStream("/static/$name")?.use { it.readBytes() }

/**
 * The installed web app of an instance with a [name] of its own (`CHIRO_APP_NAME`): its manifest
 * carries the name and the second set of icons, so two instances on one phone can be told apart.
 * Only files the offline build does not check by their hash may differ here (`web/vite.config.ts`).
 */
internal fun Route.namedApp(name: String) {
    val manifest = webFile("manifest.webmanifest")?.let { namedManifest(it.decodeToString(), name) } ?: return
    get("/manifest.webmanifest") { call.respondText(manifest, ContentType("application", "manifest+json")) }
    // Safari takes the home screen's icon from the page's link, which is the same in every instance.
    val touchIcon = webFile("apple-touch-icon-named.png") ?: return
    get("/apple-touch-icon.png") { call.respondBytes(touchIcon, ContentType.Image.PNG) }
}

/**
 * [manifest] with [name] and the named icons. They have addresses of their own (`/icon-named-…`):
 * a browser that has the app installed looks at an icon again only when its address changed.
 */
internal fun namedManifest(
    manifest: String,
    name: String,
): String {
    val base = Json.parseToJsonElement(manifest).jsonObject
    val icons =
        base.getValue("icons").jsonArray.map { icon ->
            val src =
                icon.jsonObject
                    .getValue("src")
                    .jsonPrimitive.content
            JsonObject(icon.jsonObject + ("src" to JsonPrimitive(src.replaceFirst("/icon-", "/icon-named-"))))
        }
    val own =
        mapOf<String, JsonElement>(
            "name" to JsonPrimitive(name),
            "short_name" to JsonPrimitive(name),
            "icons" to JsonArray(icons),
        )
    return JsonObject(base + own).toString()
}
