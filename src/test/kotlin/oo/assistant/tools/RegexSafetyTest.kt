package oo.assistant.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RegexSafetyTest {

    private fun guarded(text: CharSequence, budgetMs: Long, checkCancel: () -> Unit = {}) =
        DeadlineCharSequence(text, DeadlineCharSequence.deadlineAfterMillis(budgetMs), checkCancel)

    private fun assertTimesOut(pattern: String, input: String) {
        val regex = Regex(pattern)
        val start = System.nanoTime()
        try {
            regex.containsMatchIn(guarded(input, 300))
            fail("'$pattern' hätte das Zeitbudget überschreiten müssen")
        } catch (_: RegexTimeoutException) {
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("Abbruch zu spät: $elapsedMs ms", elapsedMs < 5_000)
    }

    @Test
    fun `catastrophic nested quantifier is aborted within budget`() {
        assertTimesOut("((a+)+)+b", "a".repeat(40) + "!")
    }

    @Test
    fun `catastrophic repetition is aborted within budget`() {
        assertTimesOut("(.*?,){30}z", "a,".repeat(40))
    }

    @Test
    fun `normal regex finds matches and groups`() {
        val text = guarded("foo bar baaa qux", 10_000)
        assertTrue(Regex("ba+").containsMatchIn(text))
        assertFalse(Regex("xyz").containsMatchIn(text))
        val match = Regex("b(a{2,})").find(text)!!
        assertEquals("baaa", match.value)
        assertEquals("aaa", match.groupValues[1])
        assertEquals(8, match.range.first)
    }

    @Test
    fun `subSequence keeps deadline and line anchors`() {
        val text = guarded("eins\nzwei\ndrei", 10_000)
        val line = text.subSequence(5, 9)
        assertEquals("zwei", line.toString())
        assertTrue(line is DeadlineCharSequence)
        assertTrue(Regex("^zwei$").containsMatchIn(line))
    }

    @Test
    fun `expired deadline is reported by check`() {
        val text = guarded("abc", -1)
        try {
            text.check()
            fail("abgelaufene Deadline muss gemeldet werden")
        } catch (_: RegexTimeoutException) {
        }
    }

    @Test
    fun `cancellation check is consulted while matching`() {
        class Cancelled : RuntimeException()
        var calls = 0
        val text = guarded("a".repeat(40) + "!", 60_000) {
            if (++calls > 3) throw Cancelled()
        }
        try {
            Regex("((a+)+)+b").containsMatchIn(text)
            fail("Abbruch muss durchgereicht werden")
        } catch (_: Cancelled) {
        }
    }
}
