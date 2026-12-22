package oo.assistant.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkingClockTest {
    private var nowMs = 0L
    private val clock = ThinkingClock { nowMs * 1_000_000 }

    private fun at(ms: Long, activity: StreamActivity) {
        nowMs = ms
        clock.on(activity)
    }

    @Test
    fun `retries, prompt processing and tool arguments do not count`() {
        at(0, StreamActivity.REQUEST)
        at(5_000, StreamActivity.REQUEST)
        at(7_000, StreamActivity.CHUNK)
        at(10_000, StreamActivity.THINKING)
        at(10_100, StreamActivity.TOOL_CALL)
        at(50_000, StreamActivity.TOOL_CALL)
        at(50_100, StreamActivity.CHUNK)
        assertEquals(3_000, clock.elapsedMs)
    }

    @Test
    fun `thinking that arrives as the first chunk is measured from the request`() {
        at(1_000, StreamActivity.REQUEST)
        at(5_000, StreamActivity.THINKING)
        at(5_100, StreamActivity.TEXT)
        assertEquals(4_000, clock.elapsedMs)
    }

    @Test
    fun `several thinking blocks are added up without the text between them`() {
        at(0, StreamActivity.REQUEST)
        at(1_000, StreamActivity.CHUNK)
        at(2_000, StreamActivity.THINKING)
        at(3_000, StreamActivity.THINKING)
        at(4_000, StreamActivity.TEXT)
        at(9_000, StreamActivity.TEXT)
        at(10_000, StreamActivity.THINKING)
        assertEquals(3_000, clock.elapsedMs)
    }

    @Test
    fun `phase follows the stream`() {
        assertEquals(ThinkingPhase.RUNNING, clock.phase(expected = true))
        assertEquals(ThinkingPhase.NONE, clock.phase(expected = false))
        at(1, StreamActivity.THINKING)
        assertEquals(ThinkingPhase.RUNNING, clock.phase(expected = false))
        at(2, StreamActivity.TOOL_CALL)
        assertEquals(ThinkingPhase.DONE, clock.phase(expected = true))

        // Erwartet, aber die Antwort beginnt ohne Gedankengang
        val none = ThinkingClock { 0 }
        none.on(StreamActivity.TEXT)
        assertEquals(ThinkingPhase.NONE, none.phase(expected = true))
    }
}
