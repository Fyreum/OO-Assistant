package oo.assistant.llm

import oo.assistant.llm.ReasoningEffort.DEFAULT
import oo.assistant.llm.ReasoningEffort.HIGH
import oo.assistant.llm.ReasoningEffort.LOW
import oo.assistant.llm.ReasoningEffort.MAX
import oo.assistant.llm.ReasoningEffort.MEDIUM
import oo.assistant.llm.ReasoningEffort.MINIMAL
import oo.assistant.llm.ReasoningEffort.NONE
import oo.assistant.llm.ReasoningEffort.XHIGH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningSupportTest {
    private fun routed(underlying: String?, reasoning: Boolean? = null) =
        ModelInfo("alias", null, null, null, null, supportsReasoning = reasoning, underlyingModel = underlying)

    @Test
    fun `thinking summary is only requested when the model thinks anyway`() {
        // Opus 4.7/4.8 denken ohne Angabe nicht nach: „Standard“ darf es nicht einschalten
        assertFalse(ReasoningSupport.requestsThinkingSummary("claude-opus-4-8", null, null))
        assertTrue(ReasoningSupport.requestsThinkingSummary("claude-opus-4-8", null, "high"))
        assertFalse(ReasoningSupport.requestsThinkingSummary("claude-opus-4-8", null, "none"))
        assertTrue(ReasoningSupport.requestsThinkingSummary("claude-opus-5-6", null, null))
        assertTrue(ReasoningSupport.requestsThinkingSummary("claude-fable-5-2", null, null))
        assertFalse(ReasoningSupport.requestsThinkingSummary("claude-opus-5-6", routed(null, reasoning = false), null))
    }

    @Test
    fun `known underlying model overrules the alias`() {
        assertFalse(ReasoningSupport.requestsThinkingSummary("claude-opus-5", routed("anthropic/claude-opus-4-5"), "high"))
        assertFalse(ReasoningSupport.requestsThinkingSummary("claude-opus-5", routed("openai/gpt-5.1"), "high"))
        assertTrue(ReasoningSupport.requestsThinkingSummary("smart", routed("anthropic/claude-sonnet-5-6"), null))
        // Nichtssagende ARN: Alias entscheidet
        val arn = "bedrock/arn:aws:bedrock:eu-central-1:123456789012:application-inference-profile/ab12cd34"
        assertTrue(ReasoningSupport.requestsThinkingSummary("claude-opus-5", routed(arn), null))
    }

    @Test
    fun `thinking is expected for claude models that will think`() {
        assertTrue(ReasoningSupport.expectsThinking("claude-opus-5-6", null, null))
        assertFalse(ReasoningSupport.expectsThinking("claude-opus-4-8", null, null))
        assertTrue(ReasoningSupport.expectsThinking("claude-sonnet-4-6", null, "medium"))
        assertFalse(ReasoningSupport.expectsThinking("claude-sonnet-4-6", null, "none"))
        assertFalse(ReasoningSupport.expectsThinking("gpt-5.1", null, "high"))
    }

    private fun info(
        reasoning: Boolean? = null,
        flags: Map<ReasoningEffort, Boolean> = emptyMap(),
        underlying: String? = null,
    ) = ModelInfo("alias", null, null, null, null, reasoning, flags, underlying)

    @Test
    fun `known model families by name`() {
        assertEquals(listOf(DEFAULT, MINIMAL, LOW, MEDIUM, HIGH), ReasoningSupport.levels("gpt-5-mini", null))
        assertEquals(listOf(DEFAULT, NONE, LOW, MEDIUM, HIGH), ReasoningSupport.levels("openai/gpt-5.1", null))
        assertEquals(listOf(DEFAULT, NONE, LOW, MEDIUM, HIGH, XHIGH), ReasoningSupport.levels("gpt-5.2", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH, XHIGH), ReasoningSupport.levels("gpt-5.1-codex-max", null))
        assertEquals(listOf(DEFAULT, HIGH), ReasoningSupport.levels("gpt-5-pro", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("o4-mini", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("claude-sonnet-4-5", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("bedrock/anthropic.claude-3-7-sonnet-20250219-v1:0", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("gemini-2.5-pro", null))
    }

    @Test
    fun `models without reasoning only offer standard`() {
        for (m in listOf("gpt-4o", "gpt-4.1-mini", "gpt-5-chat-latest", "claude-3-5-sonnet-20241022", "claude-3-opus", "gemini-2.0-flash")) {
            assertEquals(m, listOf(DEFAULT), ReasoningSupport.levels(m, null))
        }
        assertEquals(listOf(DEFAULT), ReasoningSupport.levels("", null))
    }

    @Test
    fun `unknown alias uses model info`() {
        assertEquals(listOf(DEFAULT), ReasoningSupport.levels("firma-gross", null))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("firma-gross", info(reasoning = true)))
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH), ReasoningSupport.levels("firma-gross", info(underlying = "anthropic/claude-opus-4-5")))
        assertEquals(listOf(DEFAULT), ReasoningSupport.levels("gpt-5", info(reasoning = false)))
    }

    @Test
    fun `explicit effort flags override name heuristics`() {
        val flags = mapOf(XHIGH to true, MAX to true, MINIMAL to false)
        assertEquals(listOf(DEFAULT, LOW, MEDIUM, HIGH, XHIGH, MAX), ReasoningSupport.levels("gpt-5", info(flags = flags)))
    }

    @Test
    fun `unsupported effort falls back to standard`() {
        val levels = ReasoningSupport.levels("claude-sonnet-4-5", null)
        assertEquals(HIGH, ReasoningSupport.sanitize(HIGH, levels))
        assertEquals(DEFAULT, ReasoningSupport.sanitize(XHIGH, levels))
    }
}
