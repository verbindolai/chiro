package chiro.core.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path

/**
 * The `names` part of `settings.json`: what the owner calls this server's vault, and what chiro calls
 * the owner. Both are only for the web app and its pushes: no AI client and no provider gets them.
 */
@Serializable
data class Names(
    /** Tells two instances apart: in the navigation, the browser's tab and the pushes. */
    val vault: String? = null,
    /** For the Overview's greeting; without it there is none. */
    val owner: String? = null,
) {
    /** The names as one line each, and none for an empty one. */
    fun tidy(): Names = Names(tidy(vault), tidy(owner))

    companion object {
        const val MAX_LENGTH = 40

        private val SPACES = Regex("[\\s\\p{Cntrl}]+")

        private fun tidy(name: String?): String? = name?.replace(SPACES, " ")?.trim()?.ifEmpty { null }
    }
}

/** Where [Names] are kept: the `names` part of `settings.json`; every other part stays as it is. */
class NamesStore(
    private val file: Path,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The names; none when the file has no `names` part, or it cannot be read as one. */
    fun get(): Names =
        SettingsFile
            .part(file, KEY)
            ?.let { runCatching { json.decodeFromJsonElement(Names.serializer(), it).tidy() }.getOrNull() }
            ?: Names()

    fun save(names: Names) = SettingsFile.write(file, KEY, json.encodeToJsonElement(Names.serializer(), names))

    companion object {
        private const val KEY = "names"

        /** In `settings.json` of chiro's data folder, else of the vault's `.chiro/`, for a run without one. */
        fun of(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): NamesStore = NamesStore(DataDir.state(vault, data).resolve(DataDir.SETTINGS))
    }
}
