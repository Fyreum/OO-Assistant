package oo.assistant.integration

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.AgentRunner
import oo.assistant.agent.RunHost
import oo.assistant.agent.RunOptions
import oo.assistant.changes.ChangeTracker
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.Role
import oo.assistant.chat.UserQuestion
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.StreamAccumulator
import oo.assistant.llm.ThinkingPhase
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.LiteLlmConnection
import oo.assistant.tools.ReadCache
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Analyse-Modus Ende-zu-Ende gegen einen Fake-LiteLLM-Server: Orchestrator ruft `run_subagents`, die Sub-Agenten
 * laufen parallel mit eigenem Verlauf und liefern Berichte, der Orchestrator schreibt den Abschlussbericht.
 */
class SubagentFlowTest : HeavyPlatformTestCase() {

    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    private val requests = CopyOnWriteArrayList<JsonObject>()
    private val inFlightSubagents = AtomicInteger()
    private val maxParallelSubagents = AtomicInteger()
    private val settings get() = AssistantSettings.get()
    private var savedParallelism = 0
    private var savedSteps = 0
    private var savedModel: String? = null
    private var savedImplementModel: String? = null
    private var savedImplementSteps = 0
    /** Orchestrator-Szenario: der Orchestrator verteilt Umsetzungen statt Untersuchungen. */
    @Volatile
    private var orchestrate = false
    /** Der Orchestrator denkt nach (ohne Text), ruft ein lesendes Tool auf und antwortet danach. */
    @Volatile
    private var think = false
    /** Je Sub-Agent-Anfrage: Titel, Beginn, Ende (ns). */
    private val timings = CopyOnWriteArrayList<Triple<String, Long, Long>>()

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        val base = Path.of(project.basePath!!)
        Files.createDirectories(base)
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
        WriteAction.runAndWait<Exception> { PsiTestUtil.addContentRoot(module, root) }
        savedParallelism = settings.subagentParallelism
        savedSteps = settings.subagentMaxIterations
        savedModel = settings.subagentModel
        savedImplementModel = settings.implementModel
        savedImplementSteps = settings.implementMaxIterations
        settings.implementModel = ""
        settings.implementMaxIterations = 10
        settings.subagentParallelism = 2
        settings.subagentMaxIterations = 5
        settings.subagentModel = ""
        executor = Executors.newCachedThreadPool()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/v1/chat/completions") { respond(it) }
        server.start()
    }

    override fun tearDown() {
        try {
            settings.subagentParallelism = savedParallelism
            settings.subagentMaxIterations = savedSteps
            settings.subagentModel = savedModel
            settings.implementModel = savedImplementModel
            settings.implementMaxIterations = savedImplementSteps
            server.stop(0)
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testOrchestratorDelegatesToParallelSubagentsAndReports() = runBlocking {
        val conv = conversation(ChatMode.ANALYZE)
        val host = RecordingHost(conv)
        AgentRunner(project, conv, ChatMode.ANALYZE, "test-model", ReadCache(), host, RunOptions(clientFactory = ::client)).run()

        // Orchestrator: Tool-Aufruf + Abschlussbericht
        val final = conv.messages.last()
        assertEquals(Role.ASSISTANT, final.role)
        assertTrue(final.content!!, final.content!!.startsWith("# Analyse: Checkout"))
        val toolResult = conv.messages.single { it.role == Role.TOOL }
        val text = toolResult.content!!
        assertFalse(text, toolResult.isError)
        assertTrue(text, text.contains("## Subagent 1/3: Preise (investigate"))
        assertTrue(text, text.contains("Bericht zu Preise"))
        assertTrue(text, text.contains("## Subagent 2/3: Webhook (verify"))
        assertTrue(text, text.contains("Bericht zu Webhook"))
        // Endlos-Sub-Agent: Schrittlimit → Abschlussantwort ohne Tools erzwungen
        assertTrue(text, text.contains("## Subagent 3/3: Endlos (investigate, 5 tool calls, "))
        assertTrue(text, text.contains("Abschluss nach Budget"))

        // Sub-Agenten laufen parallel (höchstens 2 gleichzeitig) und mit demselben Präfix wie der Orchestrator
        assertEquals(2, maxParallelSubagents.get())
        val orchestratorRequest = requests.first { !isSubagent(it) }
        val subagentRequests = requests.filter { isSubagent(it) }
        assertTrue(subagentRequests.size >= 3)
        for (r in subagentRequests) {
            assertEquals(orchestratorRequest["tools"], r["tools"])
            assertEquals(firstMessage(orchestratorRequest), firstMessage(r))
        }
        // Am Limit: genau eine Anfrage mit tool_choice "none"
        val wrapUps = subagentRequests.filter { it["tool_choice"]?.jsonPrimitive?.contentOrNull == "none" }
        assertEquals(1, wrapUps.size)

        // Token der Sub-Agenten zählen zum Eltern-Chat (je Anfrage 10 + 5)
        assertEquals(requests.size * 10, conv.usage.promptTokens)
        // Fortschritt kam beim Tool-Aufruf an
        val progress = host.events.filterIsInstance<AgentEvent.SubagentProgress>()
        assertTrue(progress.isNotEmpty())
        assertTrue(progress.all { it.callId == "call_orchestrator" })
        assertTrue(progress.last().summary, progress.last().summary.startsWith("3/3 fertig"))
        assertEquals(3, progress.last().agents.size)
        // Verläufe der Sub-Agenten: live weitergeleitet und mit dem Ergebnis gespeichert (ohne den Auftrag)
        val forwarded = host.events.filterIsInstance<AgentEvent.Subagent>()
        assertEquals(setOf(0, 1, 2), forwarded.map { it.index }.toSet())
        assertTrue(forwarded.any { it.event is AgentEvent.MessageAdded })
        assertEquals(listOf("Preise", "Webhook", "Endlos"), toolResult.subagents.map { it.title })
        val endless = toolResult.subagents[2]
        assertEquals("fertig", endless.state)
        assertEquals(5, endless.toolCalls)
        assertTrue(endless.messages.none { it.role == Role.USER })
        assertTrue(endless.messages.any { it.role == Role.TOOL })
        assertTrue(endless.messages.last().content!!, endless.messages.last().content!!.contains("Abschluss nach Budget"))
    }

    fun testCancelledSubagentsKeepTheirTranscripts() = runBlocking {
        val conv = conversation(ChatMode.ANALYZE)
        val host = RecordingHost(conv)
        val job = launch(Dispatchers.Default) {
            AgentRunner(project, conv, ChatMode.ANALYZE, "test-model", ReadCache(), host, RunOptions(clientFactory = ::client)).run()
        }
        // Abbrechen, sobald die ersten beiden fertig sind und der Endlos-Sub-Agent einen Tool-Aufruf hinter sich hat
        withTimeout(30_000) {
            while (true) {
                val endlessWorked = host.events.any { e ->
                    e is AgentEvent.Subagent && e.index == 2 && (e.event as? AgentEvent.MessageAdded)?.message?.role == Role.TOOL
                }
                val firstTwoDone = host.events.filterIsInstance<AgentEvent.SubagentProgress>().lastOrNull()
                    ?.agents?.take(2)?.all { it.state == "fertig" } == true
                if (endlessWorked && firstTwoDone) break
                delay(20)
            }
        }
        job.cancelAndJoin()

        val toolResult = conv.messages.single { it.role == Role.TOOL }
        assertTrue(toolResult.isError)
        assertEquals("Abgebrochen durch Nutzer.", toolResult.content)
        assertEquals(listOf("fertig", "fertig", "abgebrochen"), toolResult.subagents.map { it.state })
        assertTrue(toolResult.subagents[0].messages.last().content!!.contains("Bericht zu Preise"))
        val endless = toolResult.subagents[2]
        assertTrue(endless.toolCalls >= 1)
        assertTrue(endless.messages.any { it.role == Role.TOOL })
        assertEquals(Role.NOTICE, endless.messages.last().role)
    }

    fun testOrchestratorImplementsWithinWriteScopes() = runBlocking {
        orchestrate = true
        val conv = conversation(ChatMode.ORCHESTRATE)
        val host = RecordingHost(conv)
        AgentRunner(project, conv, ChatMode.ORCHESTRATE, "test-model", ReadCache(), host, RunOptions(clientFactory = ::client)).run()

        assertEquals("Fertig umgesetzt", conv.messages.last().content)
        val toolResult = conv.messages.single { it.role == Role.TOOL }
        val text = toolResult.content!!
        assertFalse(text, toolResult.isError)
        val base = Path.of(project.basePath!!)
        assertEquals("Inhalt Modul A", Files.readString(base.resolve("src/a/file.txt")))
        assertTrue(Files.exists(base.resolve("src/b/file.txt")))
        assertTrue(Files.exists(base.resolve("src/a/extra.txt")))
        // Außerhalb des Schreibbereichs (auch über ../) wurde nichts geschrieben
        assertFalse(Files.exists(base.resolve("config")))

        // Die Ablehnungen gingen an den Sub-Agenten, die geänderten Dateien an den Orchestrator
        val a = toolResult.subagents[0]
        val rejected = a.messages.filter { it.role == Role.TOOL && it.isError }
        assertEquals(2, rejected.size)
        assertTrue(rejected.all { it.content!!.contains("außerhalb deines Schreibbereichs") })
        assertEquals(listOf("src/a/file.txt (neu)"), a.changedFiles)
        assertTrue(text, text.contains("Changed files: src/a/file.txt (neu)"))
        assertTrue(text, text.contains("Changed files: src/a/extra.txt (neu)"))

        // Review: Laufnummer und Chat des Orchestrators (ein Undo-Schritt), Sub-Agent als Urheber
        val tracker = ChangeTracker.get(project)
        val snapshot = tracker.snapshot("src/a/file.txt")!!
        assertEquals(setOf(conv.runCounter), snapshot.runIds)
        assertEquals(conv.id, snapshot.conversationId)
        assertEquals(setOf("Modul A"), snapshot.authors)
        assertEquals(setOf("Nachzug A"), tracker.snapshot("src/a/extra.txt")!!.authors)
        assertNull(tracker.snapshot("config/outside.txt"))

        // Modell und Reasoning je Aufgabe
        val requestsA = requests.filter { title(it) == "Modul A" }
        assertTrue(requestsA.isNotEmpty())
        assertTrue(requestsA.all { it["model"]?.jsonPrimitive?.contentOrNull == "haiku-test" && it["reasoning_effort"]?.jsonPrimitive?.contentOrNull == "low" })
        assertTrue(requests.filter { title(it) == "Modul B" }.all { it["model"]?.jsonPrimitive?.contentOrNull == "test-model" && it["reasoning_effort"] == null })
        assertEquals("haiku-test · Niedrig", a.detail)

        // Überschneidender Bereich: „Nachzug A“ startet erst, wenn „Modul A“ fertig ist
        val endA = timings.filter { it.first == "Modul A" }.maxOf { it.third }
        val startFollowUp = timings.filter { it.first == "Nachzug A" }.minOf { it.second }
        assertTrue(startFollowUp >= endA)
    }

    fun testImplementIsRejectedOutsideOrchestratorMode() = runBlocking {
        orchestrate = true
        val conv = conversation(ChatMode.ANALYZE)
        AgentRunner(project, conv, ChatMode.ANALYZE, "test-model", ReadCache(), RecordingHost(conv), RunOptions(clientFactory = ::client)).run()
        val toolResult = conv.messages.single { it.role == Role.TOOL }
        assertTrue(toolResult.isError)
        assertTrue(toolResult.content!!, toolResult.content!!.contains("nur im Orchestrator-Modus"))
        assertTrue(requests.none { isSubagent(it) })
        assertFalse(Files.exists(Path.of(project.basePath!!).resolve("src/a/file.txt")))
    }

    fun testDelegationIsRejectedOutsideAnalyzeMode() = runBlocking {
        val conv = conversation(ChatMode.ASK)
        AgentRunner(project, conv, ChatMode.ASK, "test-model", ReadCache(), RecordingHost(conv), RunOptions(clientFactory = ::client)).run()
        val toolResult = conv.messages.single { it.role == Role.TOOL }
        assertTrue(toolResult.isError)
        assertTrue(toolResult.content!!, toolResult.content!!.contains("nur im Analyse- und Orchestrator-Modus"))
        assertTrue(requests.none { isSubagent(it) })
    }

    /** `thinking` geht nur mit, wenn das Modell ohnehin nachdenkt; Tool-Aufrufe beenden die Thinking-Anzeige. */
    fun testThinkingRequestAndPhases() = runBlocking {
        think = true
        suspend fun run(model: String): RecordingHost {
            requests.clear()
            val conv = conversation(ChatMode.ASK)
            val host = RecordingHost(conv)
            AgentRunner(project, conv, ChatMode.ASK, model, ReadCache(), host, RunOptions(clientFactory = ::client)).run()
            assertEquals("Fertig", conv.messages.last().content)
            assertEquals(2, requests.size)
            assertNotNull(conv.messages.first { it.role == Role.ASSISTANT }.reasoningMs)
            assertNull(conv.messages.last().reasoningMs)
            return host
        }

        val host = run("claude-opus-5-6")
        for (r in requests) {
            assertEquals("summarized", r["thinking"]!!.jsonObject["display"]!!.jsonPrimitive.content)
        }
        assertTrue(host.events.filterIsInstance<AgentEvent.StreamStarted>().all { it.thinkingExpected })
        // Erste Antwort: nachgedacht, dann Tool-Aufruf; zweite Antwort: Text ohne Gedankengang
        val phases = host.events.filterIsInstance<AgentEvent.StreamDelta>().map { it.thinking }
        assertEquals(ThinkingPhase.DONE, phases.first())
        assertEquals(ThinkingPhase.NONE, phases.last())

        // „Standard“ schaltet das Nachdenken bei Opus 4.8 nicht ein
        val plain = run("claude-opus-4-8")
        assertTrue(requests.none { "thinking" in it })
        assertTrue(plain.events.filterIsInstance<AgentEvent.StreamStarted>().none { it.thinkingExpected })
    }

    // ------------------------------------------------------------------ Fake-Server

    private fun respond(exchange: HttpExchange) {
        try {
            val body = StreamAccumulator.json.parseToJsonElement(exchange.requestBody.use { it.readBytes() }.toString(StandardCharsets.UTF_8)).jsonObject
            requests += body
            val lines = if (isSubagent(body)) subagentAnswer(body) else orchestratorAnswer(body)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                for (line in lines + usageLine() + "[DONE]") out.write("data: $line\n\n".toByteArray(StandardCharsets.UTF_8))
            }
        } catch (_: Exception) {
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun orchestratorAnswer(body: JsonObject): List<String> {
        val messages = body["messages"]!!.jsonArray
        if (think) {
            if (messages.any { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "tool" }) {
                return listOf(textChunk("Fertig"), finish("stop"))
            }
            val signature = """{"choices":[{"index":0,"delta":{"thinking_blocks":[{"type":"thinking","thinking":"","signature":"s"}]}}]}"""
            return listOf(signature, toolCallChunk("call_read", "get_open_editors", "{}"), finish("tool_calls"))
        }
        if (orchestrate) {
            if (messages.any { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "tool" }) {
                return listOf(textChunk("Fertig umgesetzt"), finish("stop"))
            }
            val args = buildJsonObject {
                putJsonArray("tasks") {
                    add(implementTask("Modul A", "src/a/", model = "haiku-test", reasoning = "low"))
                    add(implementTask("Modul B", "src/b/"))
                    add(implementTask("Nachzug A", "src/a/extra.txt"))
                }
            }
            return listOf(toolCallChunk("call_orchestrator", "run_subagents", args.toString()), finish("tool_calls"))
        }
        if (messages.any { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "tool" }) {
            return listOf(textChunk("# Analyse: Checkout\n\n## Zusammenfassung\nfertig"), finish("stop"))
        }
        val args = buildJsonObject {
            putJsonArray("tasks") {
                add(task("Preise", "investigate"))
                add(task("Webhook", "verify"))
                add(task("Endlos", "investigate"))
            }
        }
        return listOf(toolCallChunk("call_orchestrator", "run_subagents", args.toString()), finish("tool_calls"))
    }

    private fun subagentAnswer(body: JsonObject): List<String> {
        val current = inFlightSubagents.incrementAndGet()
        maxParallelSubagents.accumulateAndGet(current) { a, b -> maxOf(a, b) }
        try {
            Thread.sleep(150)
            val start = System.nanoTime()
            val brief = brief(body)
            val title = Regex("# Task \\d+/\\d+: (.+)").find(brief)!!.groupValues[1]
            if (brief.contains("Kind: implement")) {
                return implementAnswer(body, title).also { timings += Triple(title, start, System.nanoTime()) }
            }
            if (title == "Endlos") {
                if (body["tool_choice"]?.jsonPrimitive?.contentOrNull == "none") {
                    return listOf(textChunk("## Ergebnis\nAbschluss nach Budget"), finish("stop"))
                }
                val n = body["messages"]!!.jsonArray.size
                return listOf(toolCallChunk("call_$n", "get_open_editors", "{}"), finish("tool_calls"))
            }
            return listOf(textChunk("## Ergebnis\nBericht zu $title"), finish("stop"))
        } finally {
            inFlightSubagents.decrementAndGet()
        }
    }

    /**
     * Umsetzender Sub-Agent: schreibt erst in seinen Bereich, versucht dann außerhalb (direkt und über ../) zu schreiben
     * und meldet sich danach fertig.
     */
    private fun implementAnswer(body: JsonObject, title: String): List<String> {
        val step = body["messages"]!!.jsonArray.count { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "tool" }
        val own = when (title) {
            "Modul A" -> "src/a/file.txt"
            "Modul B" -> "src/b/file.txt"
            else -> "src/a/extra.txt"
        }
        val write = { path: String -> buildJsonObject { put("path", path); put("content", "Inhalt $title") }.toString() }
        val id = "call_${title.hashCode()}_$step"
        return when (step) {
            0 -> listOf(toolCallChunk(id, "write_file", write(own)), finish("tool_calls"))
            1 -> listOf(toolCallChunk(id, "write_file", write("config/outside.txt")), finish("tool_calls"))
            2 -> listOf(toolCallChunk(id, "write_file", write(own.substringBeforeLast('/') + "/../../config/sneaky.txt")), finish("tool_calls"))
            else -> listOf(textChunk("## Ergebnis\nFertig $title"), finish("stop"))
        }
    }

    private fun implementTask(title: String, scope: String, model: String? = null, reasoning: String? = null) = buildJsonObject {
        put("title", title)
        put("kind", "implement")
        put("instructions", "Setze $title um")
        put("write_scope", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(scope)) })
        model?.let { put("model", it) }
        reasoning?.let { put("reasoning_effort", it) }
    }

    private fun title(body: JsonObject): String? =
        brief(body).takeIf { it.contains("mode: SUBAGENT") }?.let { Regex("# Task \\d+/\\d+: (.+)").find(it)?.groupValues?.get(1) }

    private fun isSubagent(body: JsonObject) = brief(body).contains("mode: SUBAGENT")

    /** Erste Nutzernachricht (bei Sub-Agenten das Briefing). */
    private fun brief(body: JsonObject): String = body["messages"]!!.jsonArray
        .map { it.jsonObject }
        .firstOrNull { it["role"]?.jsonPrimitive?.contentOrNull == "user" }
        ?.get("content")?.let { c -> (c as? JsonArray)?.joinToString { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() } ?: c.jsonPrimitive.content }
        .orEmpty()

    private fun firstMessage(body: JsonObject) = body["messages"]!!.jsonArray.first()

    private fun task(title: String, kind: String) = buildJsonObject {
        put("title", title)
        put("kind", kind)
        put("instructions", "Prüfe $title")
    }

    private fun textChunk(text: String) = buildJsonObject {
        putJsonArray("choices") { add(buildJsonObject { put("index", 0); putJsonObject("delta") { put("content", text) } }) }
    }.toString()

    private fun toolCallChunk(id: String, name: String, arguments: String) = buildJsonObject {
        putJsonArray("choices") {
            add(buildJsonObject {
                put("index", 0)
                putJsonObject("delta") {
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("id", id)
                            put("type", "function")
                            putJsonObject("function") { put("name", name); put("arguments", arguments) }
                        })
                    })
                }
            })
        }
    }.toString()

    private fun finish(reason: String) = buildJsonObject {
        putJsonArray("choices") { add(buildJsonObject { put("index", 0); putJsonObject("delta") {}; put("finish_reason", reason) }) }
    }.toString()

    private fun usageLine() = buildJsonObject {
        putJsonArray("choices") {}
        putJsonObject("usage") { put("prompt_tokens", 10); put("completion_tokens", 5) }
    }.toString()

    // ------------------------------------------------------------------ Hilfen

    private fun client() = LiteLlmClient(LiteLlmConnection("http://127.0.0.1:${server.address.port}", "test-key"))

    private fun conversation(mode: ChatMode) = Conversation(model = "test-model", mode = mode, frozenContext = "# Project context\nName: shop").apply {
        messages += ChatMessage(Role.USER, content = "<context>\nmode: ${mode.name}\n</context>\n\nAnalysiere den Checkout.", mode = mode)
    }

    /** Wie der ChatService: Nachrichten landen im Verlauf, Ereignisse werden mitgeschrieben. */
    private class RecordingHost(private val conversation: Conversation) : RunHost {
        val events = CopyOnWriteArrayList<AgentEvent>()
        override fun append(message: ChatMessage) {
            synchronized(conversation) { conversation.messages += message }
        }
        override fun emit(event: AgentEvent) {
            events += event
        }
        override fun persist() {}
        override suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = QuestionResponse.Unavailable
    }
}
