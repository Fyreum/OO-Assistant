package oo.assistant.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ResponseTimesTest {

    private fun msg(role: Role, at: Long, runId: Int? = null) = ChatMessage(role, content = "x", runId = runId, createdAt = at)

    @Test
    fun `durations are formatted compactly`() {
        assertEquals("<1 s", Durations.format(400))
        assertEquals("42 s", Durations.format(42_900))
        assertEquals("1 min", Durations.format(60_000))
        assertEquals("3 min 5 s", Durations.format(185_000))
        assertEquals("1 h 12 min", Durations.format(4_320_000))
        assertEquals("2 h", Durations.format(7_200_000))
    }

    @Test
    fun `each sent message starts a turn that ends with the last message of its run`() {
        val messages = listOf(
            msg(Role.USER, 1_000),                 // 0  Antwort 1
            msg(Role.ASSISTANT, 3_000, runId = 1), // 1
            msg(Role.TOOL, 9_000, runId = 1),      // 2
            msg(Role.ASSISTANT, 12_000, runId = 1),// 3  Ende Antwort 1
            msg(Role.NOTICE, 50_000),              // 4  z. B. „Regeln neu geladen“ – zählt nicht
            msg(Role.USER, 60_000),                // 5  Antwort 2
            msg(Role.ASSISTANT, 61_000, runId = 2),// 6
            msg(Role.USER, 62_000, runId = 2),     // 7  Abschluss-Aufforderung im Lauf – keine neue Antwort
            msg(Role.NOTICE, 65_000, runId = 2),   // 8  Ende Antwort 2 (z. B. „Abgebrochen.“)
            msg(Role.NOTICE, 70_000),              // 9  Fehler vor dem Lauf
            msg(Role.USER, 80_000),                // 10 ohne Lauf (z. B. Inline-Antwort) – keine Dauer
            msg(Role.ASSISTANT, 81_000),           // 11
        )
        val turns = ResponseTimes.turns(messages)
        assertEquals(listOf(0 to 3, 5 to 8), turns.map { it.userIndex to it.endIndex })
        assertEquals(listOf(11_000L, 5_000L), turns.map { it.durationMs })
    }
}
