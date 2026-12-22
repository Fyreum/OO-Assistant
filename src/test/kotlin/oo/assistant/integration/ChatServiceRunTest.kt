package oo.assistant.integration

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.testFramework.HeavyPlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import oo.assistant.agent.AgentEvent
import oo.assistant.chat.ChatService
import oo.assistant.chat.Role
import oo.assistant.settings.CredentialsStore
import oo.assistant.settings.LiteLlmConnection
import oo.assistant.tools.AgentTool
import oo.assistant.tools.AgentToolProvider
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.schema
import java.util.concurrent.CopyOnWriteArrayList

/** Läufe über den ChatService (gespeicherte Zugangsdaten, Fake-LiteLLM). */
class ChatServiceRunTest : HeavyPlatformTestCase() {
    private var server: FakeLlmServer? = null
    private val started = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        // Lässt sich nicht unterbrechen – wie ein Tool, das beim Stoppen gerade schreibt
        val tool = object : AgentTool {
            override val name = "fake_slow"
            override val access = ToolAccess.READ
            override val description = name
            override val inputSchema = schema { }
            override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult = withContext(NonCancellable) {
                started.complete(Unit)
                release.await()
                ToolResult("fertig")
            }
        }
        val provider = object : AgentToolProvider {
            override fun tools(project: Project) = listOf(tool)
        }
        AgentToolProvider.EP_NAME.point.registerExtension(provider, testRootDisposable)
    }

    override fun tearDown() {
        try {
            release.complete(Unit)
            CredentialsStore.save(LiteLlmConnection("", ""))
            server?.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testStoppedRunStaysActiveUntilItHasFinished() = runBlocking {
        serve { _, _ -> listOf(FakeLlmServer.toolCall(0, "c1", "fake_slow", "{}"), FakeLlmServer.finish("tool_calls"), FakeLlmServer.DONE) }
        val service = ChatService.get(project)
        val runningAtEnd = CopyOnWriteArrayList<Boolean>()
        service.addListener(testRootDisposable) { if (it is AgentEvent.RunStateChanged && !it.running) runningAtEnd += service.isRunning }
        val conv = service.current
        assertTrue(send(service, "Los"))
        withTimeout(30_000) { started.await() }

        withContext(Dispatchers.EDT) {
            service.stop()
            // Das Tool arbeitet noch: kein neuer Chat, kein zweiter Lauf
            assertTrue(service.isRunning)
            service.newChat()
            assertSame(conv, service.current)
            assertFalse(service.send("Noch einmal", emptyList(), null))
        }
        assertTrue(runningAtEnd.isEmpty())
        release.complete(Unit)
        waitUntil { runningAtEnd.isNotEmpty() }

        assertEquals(listOf(false), runningAtEnd.toList())
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.NOTICE), conv.messages.map { it.role })
        assertEquals("[#1] fertig", conv.messages[2].content)
        assertEquals("Abgebrochen.", conv.messages.last().content)
        withContext(Dispatchers.EDT) { service.newChat() }
        assertNotSame(conv, service.current)
        assertTrue(service.current.messages.isEmpty())
    }

    /** Reasoning-Modelle können das Limit vor der ersten Ausgabe verbrauchen – dann bleibt der Anfang der Frage als Titel. */
    fun testEmptyTitleFallsBackToTheQuestion() = runBlocking {
        serve { index, _ -> if (index == 0) FakeLlmServer.answer("Antwort") else listOf(FakeLlmServer.finish("length"), FakeLlmServer.DONE) }
        val service = ChatService.get(project)
        assertTrue(send(service, "Was macht Invoice?\nDetails"))
        waitUntil { !service.isRunning }
        assertEquals(2, server!!.requests.size)
        assertTrue(server!!.requests[1]["max_tokens"]!!.jsonPrimitive.int >= 1_000)
        assertEquals("Was macht Invoice?", service.current.title)
    }

    private fun serve(answer: (Int, JsonObject) -> List<String>) {
        server = FakeLlmServer(answer).also { CredentialsStore.save(it.connection) }
    }

    private suspend fun send(service: ChatService, text: String): Boolean = withContext(Dispatchers.EDT) {
        service.setModel("test-model")
        service.send(text, emptyList(), null)
    }

    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(30_000) {
        while (!condition()) delay(10)
    }
}
