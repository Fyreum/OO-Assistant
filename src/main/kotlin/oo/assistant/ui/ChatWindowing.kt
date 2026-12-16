package oo.assistant.ui

import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Role

/**
 * Aufbau großer Chats in Abschnitten: Beim Öffnen werden nur die letzten Runden aufgebaut, ältere erst beim
 * Hochscrollen. Abschnitte beginnen immer an einer Nutzernachricht, damit Tool-Aufrufe und ihre Ergebnisse
 * (und damit Gruppen, Sub-Agenten, Rückfragen) nie getrennt werden.
 */
object ChatWindowing {
    /** Ungefährer Aufwand je Abschnitt (≈ Zeichen; Code-Blöcke und Tool-Aufrufe zählen extra). */
    const val BUDGET = 60_000

    /** Mindestens so viele Runden je Abschnitt (falls vorhanden). */
    const val MIN_TURNS = 2

    /** Ein Code-Block ist ein eigener IDE-Editor – deutlich teurer als Text. */
    private const val CODE_BLOCK_COST = 4_000
    private const val TOOL_CALL_COST = 150
    private const val SUBAGENT_COST = 400

    /**
     * Beginn des Abschnitts, der bei [to] (exklusiv) endet: Index einer Nutzernachricht (bzw. 0), sodass der Abschnitt
     * mindestens [MIN_TURNS] Runden umfasst und das [BUDGET] erreicht.
     */
    fun chunkStart(history: List<ChatMessage>, to: Int, budget: Int = BUDGET): Int {
        var cost = 0
        var turns = 0
        for (i in (to - 1) downTo 0) {
            cost += cost(history[i])
            if (isTurnStart(history[i])) {
                turns++
                if (turns >= MIN_TURNS && cost >= budget) return i
            }
        }
        return 0
    }

    /** Vom Nutzer gesendete Nachricht (nicht z. B. eine im Lauf eingefügte). */
    fun isTurnStart(msg: ChatMessage): Boolean = msg.role == Role.USER && msg.runId == null

    private fun cost(msg: ChatMessage): Int {
        val text = msg.display ?: msg.content.orEmpty()
        return text.length +
            FENCE.findAll(text).count() / 2 * CODE_BLOCK_COST +
            msg.toolCalls.size * TOOL_CALL_COST +
            msg.subagents.size * SUBAGENT_COST
    }

    private val FENCE = Regex("^ {0,3}(```|~~~)", RegexOption.MULTILINE)
}

/**
 * Abstand bis zur nächsten Aktualisierung eines Streams: das Vierfache der Dauer der letzten (seit [startNanos]),
 * mindestens [minMs], höchstens 0,5 s. So bleibt bei langen Antworten genug EDT-Zeit für Scrollen und Eingaben.
 */
fun adaptiveDelay(startNanos: Long, minMs: Int): Int =
    ((System.nanoTime() - startNanos) / 1_000_000 * 4).toInt().coerceIn(minMs, 500)

