package oo.assistant.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCostsTest {
    private val medium = ModelCosts.DEFAULT_MEDIUM_FROM
    private val high = ModelCosts.DEFAULT_HIGH_FROM

    private fun priced(input: Double?, output: Double?, underlying: String? = null) =
        ModelInfo("alias", null, null, null, null, underlyingModel = underlying, inputCostPerToken = input?.div(1e6), outputCostPerToken = output?.div(1e6))

    private fun tier(model: String, info: ModelInfo? = null) = ModelCosts.tier(model, info, medium, high)

    @Test
    fun `default thresholds put haiku green, sonnet orange, opus red`() {
        assertEquals(CostTier.LOW, tier("haiku", priced(1.0, 5.0)))
        assertEquals(CostTier.LOW, tier("haiku-5-5", priced(0.1, 0.5)))
        assertEquals(CostTier.MEDIUM, tier("sonnet", priced(3.0, 15.0)))
        assertEquals(CostTier.MEDIUM, tier("sonnet-5-5", priced(2.0, 10.0)))
        assertEquals(CostTier.HIGH, tier("opus", priced(5.0, 25.0)))
        assertEquals(CostTier.HIGH, tier("opus-5-5", priced(4.0, 20.0)))
    }

    @Test
    fun `price wins over name and only input price is extrapolated`() {
        // Alias klingt teuer, Preis ist günstig
        assertEquals(CostTier.LOW, tier("claude-opus-cheap", priced(0.1, 0.5)))
        // Nur Eingabepreis: Ausgabe ≈ 5 × Eingabe
        assertEquals(CostTier.HIGH, tier("x", priced(5.0, null)))
        assertEquals(CostTier.MEDIUM, tier("x", priced(2.0, null)))
    }

    @Test
    fun `custom thresholds`() {
        assertEquals(CostTier.HIGH, ModelCosts.tier("sonnet", priced(3.0, 15.0), 5.0, 12.0))
        assertEquals(CostTier.MEDIUM, ModelCosts.tier("haiku", priced(1.0, 5.0), 5.0, 12.0))
    }

    @Test
    fun `price exactly at a stored threshold reaches the tier`() {
        for (price in listOf(4.4, 8.1, 0.3, 12.7)) {
            val from = ModelCosts.threshold(price.toFloat())
            assertEquals(price, from, 0.0)
            assertEquals(CostTier.MEDIUM, ModelCosts.tier("x", priced(1.0, price), from, 100.0))
            assertEquals(CostTier.HIGH, ModelCosts.tier("x", priced(1.0, price), 0.1, from))
        }
        assertEquals(CostTier.LOW, ModelCosts.tier("x", priced(1.0, 4.39), 4.4, 100.0))
    }

    @Test
    fun `input price is extrapolated per model family`() {
        assertEquals(10.0, ModelCosts.outputPerMillion("gpt-5", priced(1.25, null))!!, 1e-9)
        assertEquals(CostTier.MEDIUM, tier("gpt-5", priced(1.25, null)))
        assertEquals(CostTier.MEDIUM, tier("alias", priced(1.25, null, underlying = "gemini/gemini-2.5-pro")))
        assertEquals(15.0, ModelCosts.outputPerMillion("claude-sonnet-4-6", priced(3.0, null))!!, 1e-9)
    }

    @Test
    fun `falls back to model family without price`() {
        assertEquals(CostTier.LOW, tier("claude-haiku-4-5"))
        assertEquals(CostTier.MEDIUM, tier("claude-sonnet-5-5"))
        assertEquals(CostTier.HIGH, tier("claude-opus-4-8"))
        assertEquals(CostTier.HIGH, tier("alias", priced(null, null, underlying = "anthropic/claude-fable-5-2")))
        assertEquals(CostTier.LOW, tier("gpt-5-mini"))
        assertEquals(CostTier.LOW, tier("gemini-2.5-flash"))
        assertEquals(CostTier.MEDIUM, tier("gpt-5.1"))
        assertEquals(CostTier.MEDIUM, tier("gemini-2.5-pro"))
        assertEquals(CostTier.HIGH, tier("gpt-5-pro"))
        assertNull(tier("my-internal-model"))
    }

    @Test
    fun `claude models that omit thinking text by default`() {
        assertTrue(ReasoningSupport.omitsThinkingByDefault("claude-opus-5-5"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("anthropic/claude-sonnet-5-5"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("claude-haiku-5-5"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("claude-opus-4-7"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("claude-fable-5-2"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("bedrock/global.anthropic.claude-opus-4-8"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-opus-4-6"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-sonnet-4-6"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-haiku-4-5"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-opus-4-20250514"))
        // Datum hinter dem Familiennamen ist keine Version
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-3-7-sonnet-20250219"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-3-5-haiku-20241022"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("claude-4-opus-20250514"))
        assertTrue(ReasoningSupport.omitsThinkingByDefault("claude-opus-5-20260101"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("gpt-5"))
        assertFalse(ReasoningSupport.omitsThinkingByDefault("sonnet"))
    }
}
