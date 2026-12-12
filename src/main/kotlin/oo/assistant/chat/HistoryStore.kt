package oo.assistant.chat

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Chat-Verlauf pro Projekt im IDE-System-Verzeichnis (%LOCALAPPDATA%, nicht im Projekt, nicht roamend).
 * Atomares Schreiben über temporäre Datei + Move.
 */
class HistoryStore(project: Project) {
    private val dir: Path = Path.of(PathManager.getSystemPath(), "oo-assistant", project.locationHash, "chats")
    private val indexFile: Path = dir.resolve("index.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val summarySerializer = ListSerializer(ConversationSummary.serializer())

    @Synchronized
    fun save(conversation: Conversation) {
        try {
            Files.createDirectories(dir)
            val content = json.encodeToString(Conversation.serializer(), conversation)
            writeAtomic(dir.resolve("${conversation.id}.json"), content)
            val summaries = listInternal().filter { it.id != conversation.id }.toMutableList()
            summaries += ConversationSummary(conversation.id, conversation.title, conversation.updatedAt, conversation.messages.size)
            writeAtomic(indexFile, json.encodeToString(summarySerializer, summaries.sortedByDescending { it.updatedAt }))
        } catch (e: Exception) {
            LOG.warn("Chat konnte nicht gespeichert werden", e)
        }
    }

    @Synchronized
    fun load(id: String): Conversation? = try {
        val file = dir.resolve("$id.json")
        if (file.exists()) json.decodeFromString(Conversation.serializer(), file.readText()) else null
    } catch (e: Exception) {
        LOG.warn("Chat $id konnte nicht geladen werden", e)
        null
    }

    @Synchronized
    fun list(): List<ConversationSummary> = listInternal().sortedByDescending { it.updatedAt }

    @Synchronized
    fun delete(id: String) {
        try {
            dir.resolve("$id.json").deleteIfExists()
            writeAtomic(indexFile, json.encodeToString(summarySerializer, listInternal().filter { it.id != id }))
        } catch (e: Exception) {
            LOG.warn("Chat $id konnte nicht gelöscht werden", e)
        }
    }

    /** Entfernt Chats, die älter als [retentionDays] sind. */
    @Synchronized
    fun cleanup(retentionDays: Int) {
        if (retentionDays <= 0) return
        val limit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong())
        listInternal().filter { it.updatedAt < limit }.forEach { delete(it.id) }
    }

    /** IDs aller Bilder, auf die gespeicherte Chats verweisen (Textsuche statt vollständigem Parsen). */
    @Synchronized
    fun referencedImageIds(): Set<String> {
        if (!Files.isDirectory(dir)) return emptySet()
        val ids = HashSet<String>()
        Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".json") && it != indexFile }.toList()
        }.forEach { file ->
            try {
                IMAGE_ID.findAll(file.readText()).forEach { ids += it.groupValues[1] }
            } catch (e: Exception) {
                LOG.info("Chat ${file.fileName} nicht lesbar: ${e.message}")
            }
        }
        return ids
    }

    private fun listInternal(): List<ConversationSummary> = try {
        if (indexFile.exists()) json.decodeFromString(summarySerializer, indexFile.readText()) else emptyList()
    } catch (e: Exception) {
        LOG.warn("Chat-Index defekt – wird neu aufgebaut", e)
        rebuildIndex()
    }

    private fun rebuildIndex(): List<ConversationSummary> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".json") && it != indexFile }.toList()
        }.mapNotNull { f ->
            try {
                val c = json.decodeFromString(Conversation.serializer(), f.readText())
                ConversationSummary(c.id, c.title, c.updatedAt, c.messages.size)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun writeAtomic(target: Path, content: String) {
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.writeString(tmp, content)
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private val LOG = logger<HistoryStore>()
        private val IMAGE_ID = Regex("\"id\"\\s*:\\s*\"([0-9a-f]{64})\"")
    }
}
