package oo.assistant.chat

/**
 * Schnittpunkte im Verlauf für das Bearbeiten (alles ab einer Nutzernachricht löschen) und
 * Forken (Kopie bis einschließlich der Antwort auf eine Nutzernachricht).
 */
object HistoryCuts {

    /**
     * Erster Index des Sendevorgangs der Nutzernachricht [userIndex]: unmittelbar davor angehängte
     * Kontext-Warnungen (Fehlerhinweise ohne Lauf) gehören noch dazu.
     */
    fun turnStart(messages: List<ChatMessage>, userIndex: Int): Int {
        var start = userIndex
        while (start > 0) {
            val prev = messages[start - 1]
            if (prev.role != Role.NOTICE || prev.runId != null || prev.compaction != null || !prev.isError) break
            start--
        }
        return start
    }

    /** Ende (exklusiv) des Austauschs, der mit der Nutzernachricht [userIndex] beginnt: Start des nächsten Sendevorgangs. */
    fun turnEnd(messages: List<ChatMessage>, userIndex: Int): Int {
        val nextUser = (userIndex + 1 until messages.size).firstOrNull { messages[it].role == Role.USER }
        return nextUser?.let { turnStart(messages, it) } ?: messages.size
    }

    /**
     * Gültige Komprimierung für einen gekürzten Verlauf: die jüngste, deren Hinweis noch enthalten ist
     * (ihr [Compaction.keepFromIndex] liegt immer vor dem Hinweis selbst).
     */
    fun lastCompaction(messages: List<ChatMessage>): Compaction? = messages.lastOrNull { it.compaction != null }?.compaction
}
