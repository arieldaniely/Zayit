package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.streams.toList

@Serializable
internal data class SavedTurn(
    val question: String,
    val answer: SourceAnswer,
    val steps: List<SourceStep> = emptyList(),
)

internal data class SavedChat(
    val id: UUID,
    val title: String,
    val modified: Long,
)

internal class SourceHistory(
    private val root: Path =
        Path
            .of(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"))
            .resolve("Zayit/source-assistant/chats"),
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun path(id: UUID) = root.resolve("$id.json")

    suspend fun save(
        id: UUID,
        turns: List<SavedTurn>,
    ) = withContext(Dispatchers.IO) {
        require(turns.isNotEmpty())
        Files.createDirectories(root)
        val temp = Files.createTempFile(root, "chat-", ".part")
        try {
            Files.writeString(temp, json.encodeToString(turns))
            Files.move(temp, path(id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        Unit
    }

    suspend fun list(): List<SavedChat> =
        withContext(Dispatchers.IO) {
            if (!Files.isDirectory(root)) return@withContext emptyList()
            Files.list(root).use { files ->
                files
                    .filter { it.fileName.toString().endsWith(".json") }
                    .toList()
                    .mapNotNull { file ->
                        runCatching {
                            val id = UUID.fromString(file.fileName.toString().removeSuffix(".json"))
                            SavedChat(id, read(id).first().question, Files.getLastModifiedTime(file).toMillis())
                        }.getOrNull()
                    }.sortedByDescending { it.modified }
            }
        }

    private fun read(id: UUID): List<SavedTurn> = json.decodeFromString(Files.readString(path(id)))

    suspend fun load(id: UUID): List<SavedTurn> = withContext(Dispatchers.IO) { read(id) }

    suspend fun delete(id: UUID) = withContext(Dispatchers.IO) { Files.deleteIfExists(path(id)) }
}
