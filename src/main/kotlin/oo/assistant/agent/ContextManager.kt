package oo.assistant.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Compaction
import oo.assistant.chat.Conversation
import oo.assistant.chat.Role
import oo.assistant.llm.LiteLlmClient

/**
 * Kontextbudget. Tool-Ergebnisse werden schon beim Entstehen begrenzt; erst ab einer hohen Schwelle
 * wird EINMAL gebündelt kompaktiert (neuer stabiler Präfix statt laufender Änderungen).
 */
object ContextManager {

    fun estimateTokens(text: String?): Int = ((text?.length ?: 0) / 3.5).toInt() + 4

    fun estimateTokens(messages: List<ChatMessage>): Int = messages.sumOf { m ->
        estimateTokens(m.content) + m.toolCalls.sumOf { estimateTokens(it.arguments) + 10 }
    }

    fun needsCompaction(conversation: Conversation, maxInput: Int, thresholdPercent: Int): Boolean {
        val used = conversation.lastPromptTokens.takeIf { it > 0 } ?: estimateTokens(conversation.messages)
        return used > maxInput * thresholdPercent / 100
    }

    /**
     * Schnittpunkt: ab der letzten User-Nachricht wörtlich behalten. Ist der laufende Turn selbst zu groß,
     * wird an einer späteren Assistant-Nachricht geschnitten (saubere Grenze vor Tool-Calls).
     */
    fun chooseCut(conversation: Conversation, maxInput: Int): Int? {
        val messages = conversation.messages
        val start = conversation.compaction?.keepFromIndex ?: 0
        val lastUser = messages.indexOfLast { it.role == Role.USER }
        if (lastUser <= start) {
            // Nur ein (riesiger) Turn: innerhalb schneiden
            return cutInsideTurn(messages, maxOf(start, lastUser) + 1, maxInput)
        }
        val tail = estimateTokens(messages.subList(lastUser, messages.size))
        if (tail <= maxInput * 45 / 100) return lastUser
        return cutInsideTurn(messages, lastUser + 1, maxInput) ?: lastUser
    }

    private fun cutInsideTurn(messages: List<ChatMessage>, from: Int, maxInput: Int): Int? {
        for (i in from until messages.size) {
            if (messages[i].role != Role.ASSISTANT) continue
            if (estimateTokens(messages.subList(i, messages.size)) <= maxInput * 35 / 100) return i
        }
        return null
    }

    suspend fun compact(conversation: Conversation, client: LiteLlmClient, model: String, maxInput: Int): Boolean {
        val cut = chooseCut(conversation, maxInput) ?: return false
        val start = conversation.compaction?.keepFromIndex ?: 0
        if (cut <= start) return false
        val transcript = StringBuilder()
        conversation.compaction?.let { transcript.append("Bisherige Zusammenfassung:\n").append(it.summary).append("\n\n") }
        for (m in conversation.messages.subList(start, cut)) {
            when (m.role) {
                Role.USER -> transcript.append("USER: ").append(m.content.orEmpty().take(6000)).append("\n\n")
                Role.ASSISTANT -> {
                    if (!m.content.isNullOrBlank()) transcript.append("ASSISTANT: ").append(m.content.take(6000)).append('\n')
                    m.toolCalls.forEach { transcript.append("  tool_call ").append(it.name).append(' ').append(it.arguments.take(300)).append('\n') }
                    transcript.append('\n')
                }
                Role.TOOL -> transcript.append("TOOL RESULT (").append(m.toolName).append("): ").append(m.content.orEmpty().take(1500)).append("\n\n")
                Role.NOTICE -> {}
            }
        }
        val input = transcript.toString().takeLast(maxInput * 3)
        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(listOf(
                buildJsonObject { put("role", "system"); put("content", Prompts.COMPACTION) },
                buildJsonObject { put("role", "user"); put("content", input) },
            )))
            put("max_tokens", 3000)
        }
        val summary = client.streamChat(body).content.trim()
        if (summary.isBlank()) return false
        conversation.compaction = Compaction(cut, summary)
        conversation.lastPromptTokens = 0
        return true
    }
}
