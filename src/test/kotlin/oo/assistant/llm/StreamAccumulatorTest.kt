package oo.assistant.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAccumulatorTest {

    @Test
    fun `accumulates text deltas and usage`() {
        val acc = StreamAccumulator()
        val deltas = listOf(
            """data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"Hal"}}]}""",
            """data: {"choices":[{"index":0,"delta":{"content":"lo"}}]}""",
            "",
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":1200,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":1000}}}""",
            "data: [DONE]",
        ).mapNotNull { acc.acceptLine(it) }
        assertEquals(listOf("Hal", "lo"), deltas)
        val r = acc.result()
        assertEquals("Hallo", r.content)
        assertEquals("stop", r.finishReason)
        assertEquals(1200, r.usage!!.promptTokens)
        assertEquals(1000, r.usage.cachedTokens)
        assertTrue(acc.done)
    }

    @Test
    fun `assembles fragmented parallel tool calls`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"read_file","arguments":""}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"path\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"search_text","arguments":"{\"query\":\"x\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"src/A.php\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        ).forEach { acc.acceptLine(it) }
        val calls = acc.result().toolCalls
        assertEquals(2, calls.size)
        assertEquals(ToolCall("call_a", "read_file", "{\"path\":\"src/A.php\"}"), calls[0])
        assertEquals(ToolCall("call_b", "search_text", "{\"query\":\"x\"}"), calls[1])
    }

    @Test
    fun `full function name repeated in every chunk is not duplicated`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read_file","arguments":"{\"path\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read_file","arguments":"\"a.php\"}"}}]}}]}""",
        ).forEach { acc.acceptLine(it) }
        assertEquals(listOf(ToolCall("call_a", "read_file", "{\"path\":\"a.php\"}")), acc.result().toolCalls)
    }

    @Test
    fun `cumulative function name replaces and fragments are appended`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read_f"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read_file"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"search_"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"text","arguments":"{}"}}]}}]}""",
        ).forEach { acc.acceptLine(it) }
        val calls = acc.result().toolCalls
        assertEquals(listOf("read_file", "search_text"), calls.map { it.name })
        assertEquals("{}", calls[0].arguments)
    }

    @Test
    fun `parallel calls sharing the same index are split by id`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read_file","arguments":"{\"path\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"a.php\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_b","function":{"name":"search_text","arguments":"{\"query\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"x\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        ).forEach { acc.acceptLine(it) }
        assertEquals(
            listOf(
                ToolCall("call_a", "read_file", "{\"path\":\"a.php\"}"),
                ToolCall("call_b", "search_text", "{\"query\":\"x\"}"),
            ),
            acc.result().toolCalls,
        )
    }

    @Test
    fun `id arriving after the first chunk does not start a new call`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read_file"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_late","function":{"arguments":"{}"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":2,"function":{"name":"list_files"}}]}}]}""",
        ).forEach { acc.acceptLine(it) }
        assertEquals(
            listOf(ToolCall("call_late", "read_file", "{}"), ToolCall("call_2", "list_files", "{}")),
            acc.result().toolCalls,
        )
    }

    @Test
    fun `parses anthropic style cache usage`() {
        val acc = StreamAccumulator()
        acc.acceptLine("""data: {"choices":[],"usage":{"prompt_tokens":500,"completion_tokens":1,"cache_read_input_tokens":400,"cache_creation_input_tokens":50}}""")
        val u = acc.result().usage!!
        assertEquals(400, u.cachedTokens)
        assertEquals(50, u.cacheCreationTokens)
    }

    @Test(expected = LlmException::class)
    fun `error inside stream throws`() {
        StreamAccumulator().acceptLine("""data: {"error":{"message":"Budget exceeded"}}""")
    }

    @Test
    fun `collects streamed thinking blocks with signature`() {
        val acc = StreamAccumulator()
        listOf(
            """data: {"choices":[{"delta":{"reasoning_content":"Erst ","thinking_blocks":[{"type":"thinking","thinking":"Erst "}]}}]}""",
            """data: {"choices":[{"delta":{"reasoning_content":"lesen.","thinking_blocks":[{"type":"thinking","thinking":"lesen."}]}}]}""",
            """data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","thinking":"","signature":"sig1"}]}}]}""",
            """data: {"choices":[{"delta":{"thinking_blocks":[{"type":"redacted_thinking","data":"enc"}]}}]}""",
            """data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","thinking":"ohne Signatur"}]}}]}""",
            """data: {"choices":[{"delta":{"content":"Ok"},"finish_reason":"stop"}]}""",
        ).forEach { acc.acceptLine(it) }
        val r = acc.result()
        assertEquals("Ok", r.content)
        assertEquals(
            listOf(ThinkingBlock(thinking = "Erst lesen.", signature = "sig1"), ThinkingBlock(type = "redacted_thinking", data = "enc")),
            r.thinkingBlocks,
        )
    }

    @Test
    fun `collects reasoning once although LiteLLM sends it twice`() {
        val acc = StreamAccumulator()
        val reasoningDeltas = mutableListOf<String>()
        listOf(
            """data: {"choices":[{"delta":{"reasoning_content":"Erst ","thinking_blocks":[{"type":"thinking","thinking":"Erst "}]}}]}""",
            ": keep-alive",
            """data: {"choices":[{"delta":{"reasoning_content":"lesen.","thinking_blocks":[{"type":"thinking","thinking":"lesen."}]}}]}""",
            """data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","thinking":"","signature":"sig"}]}}]}""",
            """data: {"choices":[{"delta":{"content":"Fertig"}}]}""",
        ).forEach { line ->
            acc.acceptLine(line)
            acc.lastReasoningDelta?.let { reasoningDeltas += it }
        }
        assertEquals(listOf("Erst ", "lesen."), reasoningDeltas)
        val r = acc.result()
        assertEquals("Erst lesen.", r.reasoning)
        assertEquals("Erst lesen.", r.thinkingBlocks.single().thinking)
        assertEquals("Fertig", r.content)
        assertTrue(r.thought)
    }

    @Test
    fun `separate thinking blocks are separated by a blank line`() {
        val acc = StreamAccumulator()
        val deltas = StringBuilder()
        fun accept(delta: String) {
            acc.acceptLine("""data: {"choices":[{"delta":$delta}]}""")
            acc.lastReasoningDelta?.let { deltas.append(it) }
        }
        accept("""{"reasoning_content":"Check ","thinking_blocks":[{"type":"thinking","thinking":"Check "}]}""")
        accept("""{"reasoning_content":"the config.","thinking_blocks":[{"type":"thinking","thinking":"the config."}]}""")
        accept("""{"thinking_blocks":[{"type":"thinking","thinking":"","signature":"a"}]}""")
        assertTrue(acc.lastWasThinking)
        accept("""{"content":"Text"}""")
        assertFalse(acc.lastWasThinking)
        accept("""{"thinking_blocks":[{"type":"thinking","thinking":"## Plan","signature":"b"}]}""")
        accept("""{"tool_calls":[{"index":0,"id":"c","function":{"name":"read_file","arguments":"{}"}}]}""")
        assertTrue(acc.lastWasToolCall)
        val r = acc.result()
        assertEquals("Check the config.\n\n## Plan", r.reasoning)
        assertEquals(r.reasoning, deltas.toString())
        // Die zurückgesendeten Blöcke bleiben unverändert
        assertEquals(listOf("Check the config.", "## Plan"), r.thinkingBlocks.map { it.thinking })
    }

    @Test
    fun `thinking blocks without reasoning_content and empty thinking still count as thought`() {
        val acc = StreamAccumulator()
        acc.acceptLine("""data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","thinking":"Plan"}]}}]}""")
        assertEquals("Plan", acc.lastReasoningDelta)
        acc.acceptLine("""data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","signature":"s"}]}}]}""")
        assertEquals("Plan", acc.result().reasoning)

        val omitted = StreamAccumulator()
        omitted.acceptLine("""data: {"choices":[{"delta":{"thinking_blocks":[{"type":"thinking","thinking":"","signature":"s"}]}}]}""")
        omitted.acceptLine("""data: {"choices":[{"delta":{"content":"Hallo"}}]}""")
        val r = omitted.result()
        assertEquals("", r.reasoning)
        assertTrue(r.thought)
    }
}
