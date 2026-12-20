package chiro.core.config

import chiro.core.ai.AiSettings
import chiro.core.ai.AiSettingsStore
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsFileTest {
    private val temp = createTempDirectory("chiro-settings")
    private val file = temp.resolve("settings.json")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /**
     * `settings.json` may hold a part that no store of this chiro reads, written by an earlier one.
     * The stores read their own parts as if it were not there, and writing one keeps it as it is.
     */
    @Test
    fun `a part no store reads stops no store and stays as it is`() {
        val old = """{"accounts":[{"id":"post","host":"imap.example.org"}],"everyMinutes":5}"""
        file.writeText("""{"gone":$old,"ai":{"chatRetentionDays":30}}""")
        val ai = AiSettingsStore(file)
        assertEquals(30, ai.get().chatRetentionDays)

        ai.save(AiSettings(chatRetentionDays = 14))
        val after = SettingsFile.read(file)
        assertEquals(setOf("gone", "ai"), after.keys)
        assertEquals(old, after["gone"].toString())
        assertEquals(14, ai.get().chatRetentionDays)
    }
}
