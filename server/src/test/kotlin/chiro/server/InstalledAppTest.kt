package chiro.server

import chiro.server.web.namedManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstalledAppTest {
    private val web = Path.of(System.getProperty("chiro.repoRoot")).resolve("web")
    private val standard = web.resolve("public/manifest.webmanifest").readText()

    @Test
    fun `a named instance has its name and its own icons, and all else as it was`() {
        val before = Json.parseToJsonElement(standard).jsonObject
        val named = Json.parseToJsonElement(namedManifest(standard, "chiro \"test\"")).jsonObject
        assertEquals("chiro \"test\"", named.getValue("name").jsonPrimitive.content)
        assertEquals("chiro \"test\"", named.getValue("short_name").jsonPrimitive.content)

        val changed = setOf("name", "short_name", "icons")
        assertEquals(before - changed, named - changed)

        fun icons(of: Map<String, kotlinx.serialization.json.JsonElement>) =
            of.getValue("icons").jsonArray.map { it.jsonObject }
        assertEquals(icons(before).map { it - "src" }, icons(named).map { it - "src" })
        val sources = icons(named).map { it.getValue("src").jsonPrimitive.content }
        assertTrue(sources.none { src -> icons(before).any { it.getValue("src").jsonPrimitive.content == src } })
        sources.forEach { assertTrue(web.resolve("public$it").exists(), "$it is a file of the web app") }
        assertTrue(web.resolve("public/apple-touch-icon-named.png").exists())
    }

    /** The service worker refuses a file whose hash is not the build's, and with it the whole offline app. */
    @Test
    fun `what a named instance changes is not checked by the offline build`() {
        val build = web.resolve("vite.config.ts").readText()
        val list = build.substringAfter("names.push(").substringBefore(")")
        assertTrue("'index.html'" in list, "the scan finds the list")
        for (file in listOf("manifest.webmanifest", "apple-touch-icon.png")) assertFalse(file in list, file)
    }
}
