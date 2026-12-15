package oo.assistant.chat

/** Dauer als kurzer Text: „<1 s“, „42 s“, „3 min 5 s“, „1 h 12 min“. */
object Durations {
    fun format(ms: Long): String {
        if (ms < 1000) return "<1 s"
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> if (minutes > 0) "$hours h $minutes min" else "$hours h"
            minutes > 0 -> if (seconds > 0) "$minutes min $seconds s" else "$minutes min"
            else -> "$seconds s"
        }
    }
}

/**
 * Dauer der Antworten eines Chats, allein aus den gespeicherten Zeitstempeln – funktioniert damit auch für
 * Chats, die vor dieser Anzeige entstanden sind.
 *
 * Eine Antwort beginnt mit einer Nutzernachricht ohne [ChatMessage.runId] (vom Nutzer gesendet; die Abschluss-
 * Aufforderung an Sub-Agenten trägt eine runId) und endet mit der letzten Nachricht des Agentenlaufs (runId gesetzt)
 * vor der nächsten Nutzernachricht. Hinweise ohne Lauf (z. B. „Regeln neu geladen“, manuelle Komprimierung) zählen
 * nicht mit.
 */
object ResponseTimes {
    data class Turn(val userIndex: Int, val endIndex: Int, val startedAt: Long, val endedAt: Long) {
        val durationMs: Long get() = endedAt - startedAt
    }

    fun turns(messages: List<ChatMessage>): List<Turn> {
        val result = mutableListOf<Turn>()
        var start = -1
        var end = -1
        fun close() {
            if (start >= 0 && end > start) {
                val from = messages[start].createdAt
                val to = messages[end].createdAt
                if (to >= from) result += Turn(start, end, from, to)
            }
        }
        messages.forEachIndexed { i, msg ->
            if (isTurnStart(msg)) {
                close()
                start = i
                end = -1
            } else if (start >= 0 && msg.runId != null) {
                end = i
            }
        }
        close()
        return result
    }

    private fun isTurnStart(msg: ChatMessage) = msg.role == Role.USER && msg.runId == null
}
