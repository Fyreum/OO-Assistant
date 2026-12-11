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
import org.junit.Test

class ReasoningSupportTest {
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
