package oo.assistant.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryCutsTest {

    private fun user(text: String) = ChatMessage(Role.USER, content = text, display = text)
    private fun assistant(text: String, runId: Int) = ChatMessage(Role.ASSISTANT, content = text, runId = runId)
    private fun warning(text: String) = ChatMessage(Role.NOTICE, content = text, isError = true)
    private fun compactionNotice(keepFrom: Int, number: Int, runId: Int? = null) =
        ChatMessage(Role.NOTICE, content = "komprimiert", runId = runId, compaction = Compaction(keepFromIndex = keepFrom, summary = "s$number", number = number))

    private val history = listOf(
        user("a"),                 // 0
        assistant("A", 1),         // 1
        warning("Datei fehlt"),    // 2  gehört zum Senden von b
        user("b"),                 // 3
        assistant("B", 2),         // 4
        compactionNotice(3, 1, 2), // 5
        user("c"),                 // 6
        assistant("C", 3),         // 7
    )

    @Test
    fun turnStartIncludesPrecedingContextWarnings() {
        assertEquals(2, HistoryCuts.turnStart(history, 3))
        assertEquals(0, HistoryCuts.turnStart(history, 0))
        // Komprimierungshinweise und Lauf-Hinweise gehören zum vorherigen Austausch
        assertEquals(6, HistoryCuts.turnStart(history, 6))
    }

    @Test
    fun turnEndStopsBeforeNextSend() {
        assertEquals(2, HistoryCuts.turnEnd(history, 0))
        assertEquals(6, HistoryCuts.turnEnd(history, 3))
        assertEquals(history.size, HistoryCuts.turnEnd(history, 6))
    }

    @Test
    fun lastCompactionFallsBackWhenNoticeIsCut() {
        assertEquals(1, HistoryCuts.lastCompaction(history)?.number)
        assertEquals(1, HistoryCuts.lastCompaction(history.subList(0, 6))?.number)
        assertNull(HistoryCuts.lastCompaction(history.subList(0, HistoryCuts.turnStart(history, 3))))
    }
}
