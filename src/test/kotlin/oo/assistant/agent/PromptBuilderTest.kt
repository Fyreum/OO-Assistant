package oo.assistant.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Compaction
import oo.assistant.chat.Conversation
import oo.assistant.chat.Role
import oo.assistant.llm.ThinkingBlock
import oo.assistant.llm.ToolCall
import oo.assistant.settings.CacheMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBuilderTest {
    private val tools = JsonArray(listOf(buildJsonObject { put("type", "function") }))

    private fun conversation() = Conversation(id = "c1", frozenContext = "# Project context\nName: demo").apply {
        messages += ChatMessage(Role.USER, content = "<context>mode: ASK</context>\n\nWas macht A?", display = "Was macht A?")
        messages += ChatMessage(Role.ASSISTANT, content = "", toolCalls = listOf(ToolCall("t1", "read_file", "{\"path\":\"A.php\"}")))
        messages += ChatMessage(Role.TOOL, content = "[#1] A.php ...", toolCallId = "t1", toolName = "read_file")
        messages += ChatMessage(Role.NOTICE, content = "nur UI")
    }

    /** Kern der Cache-Strategie: Request n muss exakter Präfix von Request n+1 sein (ohne Cache-Marker). */
    @Test
    fun `history is append only - previous request is a prefix of the next`() {
        for (mode in listOf(CacheMode.NONE, CacheMode.OPENAI, CacheMode.ANTHROPIC)) {
            val builder = PromptBuilder(mode, longTtl = true)
            val conv = conversation()
            val first = builder.build(conv, "m", tools, 1000, null)
            conv.messages += ChatMessage(Role.ASSISTANT, content = "A liest Dateien.")
            conv.messages += ChatMessage(Role.USER, content = "<context>mode: CODE</context>\n\nÄndere A")
            val second = builder.build(conv, "m", tools, 1000, first.lastMessageIndex)
            val m1 = normalized(first.body)
            val m2 = normalized(second.body)
            assertTrue("Präfix verletzt für $mode", m2.size > m1.size)
            assertEquals("Präfix verletzt für $mode", m1, m2.subList(0, m1.size))
            assertEquals(first.body["tools"], second.body["tools"])
        }
    }

    @Test
    fun `notice messages are never sent`() {
        val built = PromptBuilder(CacheMode.NONE, false).build(conversation(), "m", tools, 1000, null)
        val all = built.body["messages"]!!.jsonArray.toString()
        assertFalse(all.contains("nur UI"))
    }

    @Test
    fun `anthropic breakpoints on system and last message`() {
        val built = PromptBuilder(CacheMode.ANTHROPIC, longTtl = true).build(conversation(), "claude", tools, 1000, null)
        val messages = built.body["messages"]!!.jsonArray
        val system = messages[0].jsonObject["content"]!!.jsonArray
        val systemCache = system.last().jsonObject["cache_control"]!!.jsonObject
        assertEquals("1h", systemCache["ttl"]!!.jsonPrimitive.content)
        val last = messages.last().jsonObject["content"]!!.jsonArray
        assertNotNull(last.last().jsonObject["cache_control"])
        assertEquals(2, Regex("cache_control").findAll(messages.toString()).count()) // System + letzte Nachricht
    }

    @Test
    fun `openai mode sends prompt cache key and plain strings`() {
        val built = PromptBuilder(CacheMode.OPENAI, false).build(conversation(), "gpt", tools, 1000, null)
        assertEquals("oo-c1", built.body["prompt_cache_key"]!!.jsonPrimitive.content)
        assertFalse(built.body.toString().contains("cache_control"))
    }

    @Test
    fun `unanswered tool calls get a deterministic placeholder`() {
        val conv = conversation()
        conv.messages += ChatMessage(Role.ASSISTANT, content = "", toolCalls = listOf(ToolCall("t2", "read_file", "{}")))
        val history = PromptBuilder(CacheMode.NONE, false).sendableHistory(conv)
        val last = history.last()
        assertEquals(Role.TOOL, last.role)
        assertEquals("t2", last.toolCallId)
    }

    @Test
    fun `compaction replaces older messages with summary`() {
        val conv = conversation()
        conv.messages += ChatMessage(Role.USER, content = "neue Frage")
        conv.compaction = Compaction(keepFromIndex = 4, summary = "Bisher: A gelesen")
        val history = PromptBuilder(CacheMode.NONE, false).sendableHistory(conv)
        assertEquals(2, history.size)
        assertTrue(history[0].content!!.contains("Bisher: A gelesen"))
        assertEquals("neue Frage", history[1].content)
    }

    @Test
    fun `empty answers are never sent and broken arguments are repaired`() {
        val conv = conversation()
        conv.messages += ChatMessage(Role.ASSISTANT, content = " ", reasoning = "nur nachgedacht")
        conv.messages += ChatMessage(Role.USER, content = "Weiter")
        conv.messages += ChatMessage(Role.ASSISTANT, content = "\n", toolCalls = listOf(ToolCall("t2", "read_file", "{\"path\":\"A")))
        conv.messages += ChatMessage(Role.TOOL, content = "Fehler", toolCallId = "t2", toolName = "read_file")
        val messages = PromptBuilder(CacheMode.NONE, false).build(conv, "m", tools, 1000, null).body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool", "user", "assistant", "tool"), messages.map { it["role"]!!.jsonPrimitive.content })
        val call = messages[5]
        assertEquals(kotlinx.serialization.json.JsonNull, call["content"])
        assertEquals("{}", call["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun `cache mode detection`() {
        assertEquals(CacheMode.ANTHROPIC, PromptBuilder.effectiveCacheMode(CacheMode.AUTO, "claude-sonnet-4", null))
        assertEquals(CacheMode.ANTHROPIC, PromptBuilder.effectiveCacheMode(CacheMode.AUTO, "firm-coder", "anthropic"))
        assertEquals(CacheMode.OPENAI, PromptBuilder.effectiveCacheMode(CacheMode.AUTO, "azure/gpt-4.1", null))
        assertEquals(CacheMode.NONE, PromptBuilder.effectiveCacheMode(CacheMode.AUTO, "llama-3", "ollama"))
        assertEquals(CacheMode.NONE, PromptBuilder.effectiveCacheMode(CacheMode.NONE, "claude", null))
    }

    /** Entfernt Cache-Marker und vereinheitlicht Content-Arrays zu Strings – so vergleicht auch der Provider. */
    private fun normalized(body: JsonObject): List<String> = body["messages"]!!.jsonArray.map { m ->
        val obj = m.jsonObject
        val content = obj["content"]
        val text = when (content) {
            is JsonArray -> content.joinToString("") { it.jsonObject["text"]!!.jsonPrimitive.content }
            is JsonPrimitive -> content.content
            else -> "null"
        }
        JsonObject(obj + ("content" to JsonPrimitive(text))).toString()
    }

    @Test
    fun `reasoning effort is only sent when chosen`() {
        val plain = PromptBuilder(CacheMode.NONE, false).build(conversation(), "m", tools, 1000, null)
        assertFalse(plain.body.containsKey("reasoning_effort"))
        val high = PromptBuilder(CacheMode.NONE, false).build(conversation(), "m", tools, 1000, null, reasoningEffort = "high")
        assertEquals("high", high.body["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `thinking blocks are sent back only for anthropic models`() {
        val conv = conversation()
        conv.messages += ChatMessage(
            Role.ASSISTANT, content = "", toolCalls = listOf(ToolCall("t2", "read_file", "{}")),
            thinkingBlocks = listOf(ThinkingBlock(thinking = "denken", signature = "sig")),
        )
        conv.messages += ChatMessage(Role.TOOL, content = "ok", toolCallId = "t2", toolName = "read_file")
        val withThinking = PromptBuilder(CacheMode.ANTHROPIC, false, sendThinking = true).build(conv, "claude", tools, 1000, null)
        val blocks = withThinking.body["messages"]!!.jsonArray.mapNotNull { it.jsonObject["thinking_blocks"] }
        assertEquals(1, blocks.size)
        assertEquals("sig", blocks[0].jsonArray[0].jsonObject["signature"]!!.jsonPrimitive.content)
        val without = PromptBuilder(CacheMode.OPENAI, false).build(conv, "gpt", tools, 1000, null)
        assertFalse(without.body.toString().contains("thinking_blocks"))
    }
}
