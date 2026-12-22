package oo.assistant.agent

import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.PendingQuestion
import oo.assistant.llm.ThinkingPhase
import oo.assistant.llm.ToolCall
import oo.assistant.llm.Usage
import oo.assistant.tools.ToolResult

/** Ereignisse für die UI. Werden im EDT ausgeliefert. */
sealed interface AgentEvent {
    data class ConversationChanged(val conversationId: String) : AgentEvent
    data class MessageAdded(val message: ChatMessage, val index: Int) : AgentEvent
    /** Neue Anfrage; [thinkingExpected]: das Modell denkt voraussichtlich zuerst nach (Anzeige sofort). */
    data class StreamStarted(val thinkingExpected: Boolean = false) : AgentEvent
    /** Bisheriger Stand der gestreamten Antwort: Text, Gedankengang ([reasoning], leer = keiner) und dessen Stand. */
    data class StreamDelta(
        val fullText: String,
        val reasoning: String = "",
        val thinking: ThinkingPhase = ThinkingPhase.NONE,
    ) : AgentEvent
    data class ToolStarted(val call: ToolCall, val description: String) : AgentEvent
    data class ToolFinished(val call: ToolCall, val result: ToolResult) : AgentEvent
    data class RunStateChanged(val running: Boolean) : AgentEvent
    data class UsageUpdated(val last: Usage, val contextTokens: Int, val maxContextTokens: Int) : AgentEvent
    data class Status(val text: String?) : AgentEvent
    data object AttachmentsChanged : AgentEvent
    /** Das Modell wartet auf Antworten des Nutzers. */
    data class QuestionAsked(val question: PendingQuestion) : AgentEvent
    /** Rückfrage beantwortet, übersprungen oder abgebrochen. */
    data class QuestionClosed(val id: String) : AgentEvent
    /**
     * Fortschritt der Sub-Agenten eines `run_subagents`-Aufrufs ([callId]): [summary] für die Statuszeile,
     * [agents] der Stand je Sub-Agent (Reihenfolge der Aufgaben).
     */
    data class SubagentProgress(val callId: String, val summary: String, val agents: List<SubagentStatus>) : AgentEvent
    /**
     * Ereignis aus dem Lauf des Sub-Agenten [index] eines `run_subagents`-Aufrufs ([callId]) – für die eingerückte
     * Anzeige seines Verlaufs. [event] ist [MessageAdded] (Nachricht schon für die Anzeige gekürzt), [StreamStarted],
     * [StreamDelta] oder [ToolFinished].
     */
    data class Subagent(val callId: String, val index: Int, val event: AgentEvent) : AgentEvent
    /** Modus des aktuellen Chats wurde geändert (z. B. durch „Auswahl erklären“). */
    data class ModeChanged(val mode: ChatMode) : AgentEvent
}
