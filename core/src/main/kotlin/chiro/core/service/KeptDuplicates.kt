package chiro.core.service

import chiro.core.config.DataDir
import chiro.core.util.DurableFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Documents with the same bytes that the owner keeps in more than one place on purpose, so the
 * doctor stops asking about them. Each entry is the ids of the documents seen when the owner
 * said so: a further copy is a new question. It is this server's memory, not part of the vault.
 */
class KeptDuplicates(
    private val file: Path,
) {
    @Serializable
    private data class Record(
        val keptDuplicates: List<List<String>> = emptyList(),
    )

    private fun read(): List<Set<String>> =
        runCatching {
            if (file.exists()) {
                JSON
                    .decodeFromString<Record>(
                        file.readText(),
                    ).keptDuplicates
                    .map { it.toSet() }
            } else {
                null
            }
        }.getOrNull().orEmpty()

    /** Whether the owner keeps all of [documents], alone or among others. */
    @Synchronized
    fun has(documents: Set<String>): Boolean = read().any { it.containsAll(documents) }

    /** Remembers that [documents] stay where they are. */
    @Synchronized
    fun keep(documents: Set<String>) {
        require(documents.size > 1) { "a duplicate is at least two documents" }
        write(read().filterNot { documents.containsAll(it) } + listOf(documents))
    }

    /** Asks about [documents] again. */
    @Synchronized
    fun forget(documents: Set<String>) = write(read().filterNot { it.containsAll(documents) })

    private fun write(kept: List<Set<String>>) {
        DataDir.ensure(file.parent)
        DurableFile.replace(file, JSON.encodeToString(Record.serializer(), Record(kept.map { it.sorted() })))
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Those of the instance whose vault is [vault] and whose data folder is [data]. */
        fun of(
            vault: Path,
            data: Path? = DataDir.locate(),
        ) = KeptDuplicates(DataDir.state(vault, data).resolve(DataDir.DOCTOR))
    }
}
