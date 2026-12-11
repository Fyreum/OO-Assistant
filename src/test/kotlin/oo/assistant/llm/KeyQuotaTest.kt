package oo.assistant.llm

import oo.assistant.ui.QuotaButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration
import java.time.Instant

class KeyQuotaTest {
    @Test
    fun `parses key info with budget and reset`() {
        val q = KeyQuota.parse(
            """{"key":"abc","info":{"key_alias":"dev-team","spend":1.57,"max_budget":3.0,
               "budget_duration":"30d","budget_reset_at":"2026-12-26T13:03:00.123456+00:00"}}""",
        )!!
        assertEquals(1.57, q.spend, 1e-9)
        assertEquals(3.0, q.maxBudget!!, 1e-9)
        assertEquals("dev-team", q.keyAlias)
        assertEquals("30d", q.budgetDuration)
        assertEquals(Instant.parse("2026-12-26T13:03:00.123456Z"), q.budgetResetAt)
        assertEquals(1.43, q.remaining!!, 1e-9)
    }

    @Test
    fun `no limit and naive timestamps`() {
        val q = KeyQuota.parse("""{"info":{"spend":0.5,"max_budget":null,"budget_reset_at":"2026-12-26 13:03:00"}}""")!!
        assertNull(q.maxBudget)
        assertNull(q.usedFraction)
        assertEquals(Instant.parse("2026-12-26T13:03:00Z"), q.budgetResetAt)
    }

    @Test
    fun `budget table fallback and overspend`() {
        val q = KeyQuota.parse("""{"info":{"spend":12,"litellm_budget_table":{"max_budget":10,"budget_duration":"1mo"}}}""")!!
        assertEquals(10.0, q.maxBudget!!, 1e-9)
        assertEquals(1.0, q.usedFraction!!, 1e-9)
        assertEquals(0.0, q.remaining!!, 1e-9)
        assertEquals("1mo", q.budgetDuration)
    }

    @Test
    fun `missing spend yields null`() {
        assertNull(KeyQuota.parse("""{"info":{}}"""))
    }

    @Test
    fun `formatting helpers`() {
        assertEquals("77 %", QuotaButton.percent(0.776))
        assertEquals("< 1 %", QuotaButton.percent(0.004))
        assertEquals("4 Std. 3 Min.", QuotaButton.duration(Duration.ofMinutes(4 * 60 + 3)))
        assertEquals("14 T. 2 Std.", QuotaButton.duration(Duration.ofHours(14 * 24 + 2)))
        assertEquals("30 Tage", QuotaButton.budgetPeriod("30d"))
        assertEquals("1 Monat", QuotaButton.budgetPeriod("1mo"))
        assertEquals("1,43 \$", QuotaButton.money(1.43).replace(' ', ' '))
    }
}
