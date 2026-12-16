package oo.assistant.ui

import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Role
import oo.assistant.llm.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatWindowingTest {

    private fun turn(textLength: Int): List<ChatMessage> = listOf(
        ChatMessage(Role.USER, content = "frage"),
        ChatMessage(Role.ASSISTANT, content = "", toolCalls = listOf(ToolCall("c", "read_file", "{}"))),
        ChatMessage(Role.TOOL, content = "x", toolCallId = "c", toolName = "read_file"),
        ChatMessage(Role.ASSISTANT, content = "a".repeat(textLength)),
    )

    @Test
    fun `small chat is rendered completely`() {
        val history = turn(100) + turn(100) + turn(100)
        assertEquals(0, ChatWindowing.chunkStart(history, history.size))
    }

    @Test
    fun `chunk starts at a user message and covers the budget`() {
        val history = (1..10).flatMap { turn(30_000) }
        val start = ChatWindowing.chunkStart(history, history.size)
        // Je Runde ~30k: zwei Runden erreichen das Budget von 60k
        assertEquals(history.size - 8, start)
        assertEquals(Role.USER, history[start].role)
        // Nächster Abschnitt schließt lückenlos an
        assertEquals(start - 8, ChatWindowing.chunkStart(history, start))
    }

    @Test
    fun `at least two turns even if one turn exceeds the budget`() {
        val history = turn(10) + turn(500_000) + turn(500_000)
        assertEquals(4, ChatWindowing.chunkStart(history, history.size))
    }

    @Test
    fun `messages inserted during a run do not start a chunk`() {
        val history = turn(40_000) + listOf(ChatMessage(Role.USER, content = "nachgereicht", runId = 1)) + turn(40_000)
        // Die eingefügte Nutzernachricht (Index 4) ist keine Grenze; die zweite Runde beginnt bei 5
        assertEquals(0, ChatWindowing.chunkStart(history, history.size))
    }

    @Test
    fun `code blocks count extra`() {
        val code = "```php\n\$a = 1;\n```\n"
        val history = (1..20).flatMap { turn(10) + ChatMessage(Role.ASSISTANT, content = code.repeat(4)) }
        // 4 Blöcke × 4000 = 16k je Runde: vier Runden für 60k
        assertEquals(history.size - 4 * 5, ChatWindowing.chunkStart(history, history.size))
    }
}
