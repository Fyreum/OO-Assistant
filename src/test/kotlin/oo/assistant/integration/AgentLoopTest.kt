package oo.assistant.integration

import com.intellij.openapi.project.Project
import com.intellij.testFramework.HeavyPlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.AgentRunner
import oo.assistant.agent.RunHost
import oo.assistant.agent.RunOptions
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.Role
import oo.assistant.chat.UserQuestion
import oo.assistant.llm.LiteLlmClient
import oo.assistant.tools.AgentTool
import oo.assistant.tools.AgentToolProvider
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.optString
import oo.assistant.tools.schema
import java.util.concurrent.CopyOnWriteArrayList

/** Agenten-Schleife gegen einen Fake-LiteLLM-Server: Abbruch mitten in Tool-Aufrufen, kaputte Argumente, leere Antworten. */
class AgentLoopTest : HeavyPlatformTestCase() {

    private val executed = CopyOnWriteArrayList<String>()
    private val hanging = CompletableDeferred<Unit>()
    private var server: FakeLlmServer? = null

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        val provider = object : AgentToolProvider {
            override fun tools(project: Project) = listOf(
                FakeTool("fake_read", ToolAccess.READ) { args ->
                    readCache.remember("fake:" + args.optString("value"), 1, callNumber)
                    ToolResult("gelesen: ${args.optString("value")}")
                },
                FakeTool("fake_write", ToolAccess.WRITE) { args -> ToolResult("geschrieben: ${args.optString("value")}") },
                FakeTool("fake_hang_read", ToolAccess.READ) {
                    readCache.remember("fake:hang", 1, callNumber)
                    hang()
                },
                FakeTool("fake_hang_write", ToolAccess.WRITE) { hang() },
            )
        }
        AgentToolProvider.EP_NAME.point.registerExtension(provider, testRootDisposable)
    }

    override fun tearDown() {
        try {
            server?.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private suspend fun hang(): ToolResult {
        hanging.complete(Unit)
        awaitCancellation()
    }

    private inner class FakeTool(
        override val name: String,
        override val access: ToolAccess,
        private val block: suspend ToolContext.(JsonObject) -> ToolResult,
    ) : AgentTool {
        override val description = name
        override val inputSchema = schema { string("value", "Wert", required = false) }
        override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
            executed += name + ":" + args.optString("value")
            return ctx.block(args)
        }
    }

    fun testCancelKeepsFinishedToolResults() = runBlocking {
        val conv = conversation()
        val cache = ReadCache()
        cancelWhileHanging(
            conv, cache,
            FakeLlmServer.toolCall(0, "w1", "fake_write", """{"value":"a"}"""),
            FakeLlmServer.toolCall(1, "r1", "fake_read", """{"value":"b"}"""),
            FakeLlmServer.toolCall(2, "r2", "fake_hang_read", "{}"),
            FakeLlmServer.toolCall(3, "w2", "fake_write", """{"value":"nie"}"""),
        )
        val results = conv.messages.filter { it.role == Role.TOOL }
        assertEquals(listOf("w1", "r1", "r2", "w2"), results.map { it.toolCallId })
        assertEquals("[#1] geschrieben: a", results[0].content)
        assertFalse(results[0].isError)
        assertEquals("[#2] gelesen: b", results[1].content)
        assertEquals("Abgebrochen durch Nutzer.", results[2].content)
        assertTrue(results[2].isError)
        assertEquals("Abgebrochen durch Nutzer.", results[3].content)
        assertFalse(executed.any { it.contains("nie") })
        // Nur was wirklich im Verlauf steht, gilt als gelesen
        assertEquals(2, cache.check("fake:b", 1))
        assertNull(cache.check("fake:hang", 1))
        assertEquals("Abgebrochen.", conv.messages.last().content)
    }

    fun testCancelledWriteIsReportedAsPossiblyApplied() = runBlocking {
        val conv = conversation()
        cancelWhileHanging(conv, ReadCache(), FakeLlmServer.toolCall(0, "w1", "fake_hang_write", "{}"))
        val result = conv.messages.single { it.role == Role.TOOL }
        assertTrue(result.isError)
        assertTrue(result.content, result.content!!.contains("kann bereits ganz oder teilweise ausgeführt sein"))
    }

    /** Fallback-IDs (`call_0`) wiederholen sich je Antwort: frühere Ergebnisse dürfen offene Aufrufe nicht verdecken. */
    fun testRepeatedCallIdsStillGetAnAnswer() = runBlocking {
        val conv = conversation()
        cancelWhileHanging(conv, ReadCache(), FakeLlmServer.toolCall(0, "call_0", "fake_hang_read", "{}"), first = FakeLlmServer.toolCall(0, "call_0", "fake_read", "{}"))
        assertEquals(2, conv.messages.count { it.role == Role.TOOL })
    }

    fun testInvalidArgumentsAreNotExecutedAndNotStored() = runBlocking {
        val conv = conversation()
        run(conv) { index, _ ->
            if (index == 0) {
                listOf(
                    FakeLlmServer.toolCall(0, "ok", "fake_read", """{"value":"a"}"""),
                    FakeLlmServer.toolCall(1, "cut", "fake_write", """{"value":"halb"""),
                    FakeLlmServer.toolCall(2, "text", "fake_write", "\"kein Objekt\""),
                    // Abschluss ohne „length“: manche Provider melden trotz abgeschnittener Argumente „tool_calls“
                    FakeLlmServer.finish("tool_calls"), FakeLlmServer.DONE,
                )
            } else {
                FakeLlmServer.answer("Fertig")
            }
        }
        assertEquals(listOf("fake_read:a"), executed.toList())
        val results = conv.messages.filter { it.role == Role.TOOL }
        assertFalse(results[0].isError)
        assertTrue(results[1].content, results[1].content!!.contains("kein vollständiges, gültiges JSON-Objekt"))
        assertTrue(results[2].isError)
        val sent = FakeLlmServer.messages(server!!.requests[1]).first { it["role"]!!.jsonPrimitive.content == "assistant" }
        val arguments = sent["tool_calls"]!!.jsonArray.map { it.jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content }
        assertEquals(listOf("""{"value":"a"}""", "{}", "{}"), arguments)
        arguments.forEach { Json.parseToJsonElement(it).jsonObject }
    }

    fun testEmptyAnswerDoesNotBreakTheChat() = runBlocking {
        val conv = conversation()
        run(conv) { _, _ -> listOf(FakeLlmServer.finish("length"), FakeLlmServer.DONE) }
        conv.messages += ChatMessage(Role.USER, content = "Weiter", mode = ChatMode.CODE)
        server!!.close()
        run(conv) { _, _ -> FakeLlmServer.answer("Geht wieder") }
        assertEquals("Geht wieder", conv.messages.last().content)
        for (message in FakeLlmServer.messages(server!!.requests.single())) {
            assertFalse(message.toString(), (message["content"] ?: JsonNull) is JsonNull)
        }
    }

    fun testStreamWithoutEndIsAnError() = runBlocking {
        val conv = conversation()
        run(conv) { _, _ -> listOf(FakeLlmServer.text("Halbe Ant"), FakeLlmServer.toolCall(0, "w", "fake_write", "{}")) }
        assertTrue(executed.isEmpty())
        val last = conv.messages.last()
        assertEquals(Role.NOTICE, last.role)
        assertTrue(last.isError)
        assertTrue(last.content, last.content!!.contains("brach vorzeitig ab"))
        assertEquals(1, server!!.requests.size)
    }

    // ------------------------------------------------------------------ Hilfen

    private suspend fun cancelWhileHanging(conv: Conversation, cache: ReadCache, vararg calls: String, first: String? = null) = kotlinx.coroutines.coroutineScope {
        val rounds = listOfNotNull(first?.let { listOf(it) }, calls.toList())
        val job = launch(Dispatchers.Default) {
            run(conv, cache) { index, _ -> rounds[index] + FakeLlmServer.finish("tool_calls") + FakeLlmServer.DONE }
        }
        withTimeout(30_000) { hanging.await() }
        job.cancelAndJoin()
    }

    private suspend fun run(conv: Conversation, cache: ReadCache = ReadCache(), answer: (Int, JsonObject) -> List<String>) {
        val fake = FakeLlmServer(answer).also { server = it }
        AgentRunner(
            project, conv, ChatMode.CODE, "test-model", cache, Host(conv), RunOptions(clientFactory = { LiteLlmClient(fake.connection) }),
        ).run()
    }

    private fun conversation() = Conversation(model = "test-model", mode = ChatMode.CODE, frozenContext = "# Project context\nName: demo").apply {
        messages += ChatMessage(Role.USER, content = "Los", mode = ChatMode.CODE)
    }

    private class Host(private val conversation: Conversation) : RunHost {
        override fun append(message: ChatMessage) {
            synchronized(conversation) { conversation.messages += message }
        }
        override fun emit(event: AgentEvent) {}
        override fun persist() {}
        override suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = QuestionResponse.Unavailable
    }
}
