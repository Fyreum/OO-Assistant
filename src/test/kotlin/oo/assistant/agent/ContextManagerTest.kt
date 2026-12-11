package oo.assistant.agent

import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Compaction
import oo.assistant.chat.Conversation
import oo.assistant.chat.Role
import oo.assistant.llm.LlmException
import oo.assistant.llm.ToolCall
import oo.assistant.settings.CacheMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextManagerTest {

    private fun user(text: String) = ChatMessage(Role.USER, content = "<context>mode: CODE</context>\n\n$text", display = text)
    private fun assistant(text: String = "", vararg calls: ToolCall) = ChatMessage(Role.ASSISTANT, content = text, toolCalls = calls.toList())
    private fun tool(id: String, name: String, text: String, error: Boolean = false) =
        ChatMessage(Role.TOOL, content = text, toolCallId = id, toolName = name, isError = error)

    private fun turn(n: Int, resultChars: Int): List<ChatMessage> = listOf(
        user("Aufgabe $n"),
        assistant("", ToolCall("r$n", "read_file", """{"path":"src/A$n.php"}""")),
        tool("r$n", "read_file", "x".repeat(resultChars)),
        assistant("Erledigt $n"),
    )

    @Test
    fun `window reserves output and keeps a buffer`() {
        val w = ContextManager.Window(maxInput = 200_000, maxOutput = 8_192)
        assertEquals(200_000 - 8_192, w.effective)
        assertEquals(minOf(w.effective * 80 / 100, w.effective - 13_000), w.threshold(80))
        assertTrue(w.threshold(95) <= w.effective - 13_000)
        assertEquals(40_000, w.keepTailTokens)
        assertEquals(19_180, w.userMessagesTokens)
    }

    @Test
    fun `auto cut keeps the current turn when it fits`() {
        val messages = turn(1, 2_000) + turn(2, 2_000) + turn(3, 2_000)
        assertEquals(8, ContextManager.chooseCut(messages, 0, keepTailTokens = 10_000, manual = false))
    }

    @Test
    fun `auto cut inside a huge turn happens before an assistant message`() {
        val messages = turn(1, 1_000) + listOf(
            user("Großer Umbau"),
            assistant("", ToolCall("a", "read_file", "{}")), tool("a", "read_file", "y".repeat(50_000)),
            assistant("", ToolCall("b", "read_file", "{}")), tool("b", "read_file", "z".repeat(3_000)),
        )
        val cut = ContextManager.chooseCut(messages, 0, keepTailTokens = 2_000, manual = false)!!
        assertEquals(Role.ASSISTANT, messages[cut].role)
        assertEquals(7, cut)
    }

    @Test
    fun `cut makes progress or returns null`() {
        val messages = turn(1, 100)
        assertNull(ContextManager.chooseCut(messages, messages.size, 10_000, manual = false))
        assertEquals(messages.size, ContextManager.chooseCut(messages, 0, 10_000, manual = true))
        // Neuer Turn nach früherer Komprimierung
        val more = messages + turn(2, 100)
        assertEquals(4, ContextManager.chooseCut(more, 0, 10_000, manual = false))
        assertTrue(ContextManager.chooseCut(more, 4, 10_000, manual = false)!! > 4)
    }

    @Test
    fun `user messages are kept newest first within budget, chronological order`() {
        val previous = Compaction(keepFromIndex = 0, summary = "s", userMessages = listOf("ganz alt"))
        val range = listOf(user("eins"), assistant("a"), user("zwei"), user("drei"))
        val all = ContextManager.selectUserMessages(previous, range, budgetTokens = 10_000)
        assertEquals(listOf("ganz alt", "eins", "zwei", "drei"), all)

        val big = listOf(user("A".repeat(7_000)), user("neu"))
        val limited = ContextManager.selectUserMessages(null, big, budgetTokens = 1_000)
        assertEquals("neu", limited.last())
        assertTrue(limited.first().endsWith("…[gekürzt]"))
        assertTrue(limited.first().length < 4_000)
    }

    @Test
    fun `files are collected from successful tool calls`() {
        val range = listOf(
            ChatMessage(Role.USER, content = "x", attachments = listOf(AttachmentRef("src/Att.php"), AttachmentRef(".", isDirectory = true))),
            assistant("", ToolCall("1", "read_file", """{"path":"src/A.php"}"""), ToolCall("2", "edit_file", """{"path":"src/A.php"}""")),
            tool("1", "read_file", "ok"), tool("2", "edit_file", "ok"),
            assistant("", ToolCall("3", "move_file", """{"from":"src/Old.php","to":"src/New.php"}"""), ToolCall("4", "write_file", """{"path":"src/Fail.php"}""")),
            tool("3", "move_file", "ok"), tool("4", "write_file", "denied", error = true),
        )
        val previous = Compaction(0, "s", changedFiles = listOf("src/Prev.php"), readFiles = listOf("src/Read.php"))
        val (changed, read) = ContextManager.collectFiles(previous, range)
        assertEquals(listOf("src/Prev.php", "src/A.php", "src/Old.php", "src/New.php"), changed)
        assertEquals(listOf("src/Read.php", "src/Att.php"), read)
    }

    @Test
    fun `summary is extracted without analysis`() {
        assertEquals("Kern", ContextManager.extractSummary("<analysis>denken</analysis>\n<summary>\nKern\n</summary>"))
        assertEquals("Kern ohne Ende", ContextManager.extractSummary("<analysis>x</analysis><summary>Kern ohne Ende"))
        assertEquals("Nur Text", ContextManager.extractSummary("<analysis>x</analysis>\nNur Text"))
    }

    @Test
    fun `summary message is deterministic and contains all parts`() {
        val c = Compaction(5, "## Ziel\nA", number = 2, userMessages = listOf("Bitte A"), changedFiles = listOf("a.php"), readFiles = listOf("b.php"))
        val text = ContextManager.summaryMessage(c)
        assertEquals(text, ContextManager.summaryMessage(c.copy(createdAt = 1, tokensAfter = 99)))
        assertTrue(text.startsWith("[Context summary #2]"))
        assertTrue(text.contains("<summary>\n## Ziel\nA\n</summary>"))
        assertTrue(text.contains("Bitte A"))
        assertTrue(text.contains("Modified: a.php"))
        assertTrue(text.contains("Read: b.php"))
    }

    @Test
    fun `sendable history starts with summary and drops orphaned tool results`() {
        val conv = Conversation(id = "c").apply { messages += turn(1, 10) + turn(2, 10) }
        conv.compaction = Compaction(keepFromIndex = 6, summary = "Bisher")
        val history = PromptBuilder(CacheMode.NONE, false).sendableHistory(conv)
        assertEquals(Role.USER, history[0].role)
        assertTrue(history[0].content!!.contains("Bisher"))
        assertEquals(listOf(Role.USER, Role.ASSISTANT), history.map { it.role })
    }

    @Test
    fun `current tokens add messages appended after the last measurement`() {
        val conv = Conversation(id = "c").apply { messages += turn(1, 10) }
        conv.lastPromptTokens = 50_000
        conv.lastPromptMessageCount = conv.messages.size
        assertEquals(50_000, ContextManager.currentTokens(conv, overheadTokens = 1_000))
        conv.messages += tool("x", "read_file", "q".repeat(35_000))
        assertTrue(ContextManager.currentTokens(conv, 1_000) >= 60_000)
        conv.lastPromptTokens = 0
        val estimated = ContextManager.currentTokens(conv, 1_000)
        assertTrue(estimated in 1_000..20_000)
    }

    @Test
    fun `needs compaction above threshold`() {
        val conv = Conversation(id = "c").apply { messages += turn(1, 10) }
        val w = ContextManager.Window(100_000, 8_000)
        conv.lastPromptTokens = 70_000
        conv.lastPromptMessageCount = conv.messages.size
        assertFalse(ContextManager.needsCompaction(conv, w, 80, 0))
        conv.lastPromptTokens = 75_000
        assertTrue(ContextManager.needsCompaction(conv, w, 80, 0))
    }

    @Test
    fun `context overflow detection`() {
        assertTrue(ContextManager.isContextOverflow(LlmException("LiteLLM-Fehler 400: litellm.ContextWindowExceededError: prompt is too long", 400)))
        assertTrue(ContextManager.isContextOverflow(LlmException("LiteLLM-Fehler 400: This model's maximum context length is 128000 tokens", 400)))
        assertFalse(ContextManager.isContextOverflow(LlmException("LiteLLM-Fehler 400: invalid tool schema", 400)))
        assertFalse(ContextManager.isContextOverflow(LlmException("LiteLLM-Fehler 500: context length", 500)))
        assertFalse(ContextManager.isContextOverflow(LlmException("Timeout")))
    }
}
