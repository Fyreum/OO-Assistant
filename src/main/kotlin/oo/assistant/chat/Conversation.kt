package oo.assistant.chat

import kotlinx.serialization.Serializable
import oo.assistant.llm.ToolCall
import oo.assistant.llm.Usage
import oo.assistant.tools.ToolAccess
import java.util.UUID

enum class ChatMode(val label: String, val allowed: Set<ToolAccess>) {
    ASK("Ask", setOf(ToolAccess.READ)),
    PLAN("Plan", setOf(ToolAccess.READ)),
    CODE("Code", setOf(ToolAccess.READ, ToolAccess.WRITE)),
    ;

    override fun toString(): String = label
}

enum class Role { USER, ASSISTANT, TOOL, NOTICE }

@Serializable
data class AttachmentRef(
    val path: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val isDirectory: Boolean = false,
    /** Hash des Inhalts beim Senden – erkennt spätere Änderungen. */
    val contentHash: Int? = null,
    /** Nur Basis für Änderungserkennung, nicht in der UI anzeigen. */
    val hidden: Boolean = false,
) {
    val label: String
        get() = if (isDirectory && (path == "." || path.isEmpty())) "Projektstruktur" else buildString {
            append(path.substringAfterLast('/'))
            if (startLine != null) append(":").append(startLine).append(if (endLine != null && endLine != startLine) "-$endLine" else "")
        }
}

@Serializable
data class ChatMessage(
    val role: Role,
    /** Exakt so an das Modell gesendeter Inhalt – nach dem Senden unveränderlich (Cache-Präfix). */
    val content: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    /** Nur UI: ursprünglicher Nutzertext ohne Kontextblock. */
    val display: String? = null,
    val attachments: List<AttachmentRef> = emptyList(),
    val mode: ChatMode? = null,
    val runId: Int? = null,
    val isError: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val sentToModel: Boolean get() = role != Role.NOTICE
}

@Serializable
data class Compaction(
    /** Index der ersten Nachricht, die nach der Zusammenfassung wörtlich gesendet wird. */
    val keepFromIndex: Int,
    val summary: String,
)

@Serializable
data class Conversation(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "Neuer Chat",
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    val messages: MutableList<ChatMessage> = mutableListOf(),
    var model: String = "",
    var mode: ChatMode = ChatMode.ASK,
    /** Beim Chat-Start eingefroren (Regeln + Projektkontext) für stabilen Cache-Präfix. */
    var frozenContext: String? = null,
    var frozenRulesHash: Int? = null,
    var compaction: Compaction? = null,
    var usage: Usage = Usage(),
    var lastPromptTokens: Int = 0,
    var runCounter: Int = 0,
    var titleGenerated: Boolean = false,
)

@Serializable
data class ConversationSummary(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messageCount: Int,
)
