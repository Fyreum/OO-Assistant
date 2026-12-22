package oo.assistant.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.PromptLibrary
import oo.assistant.chat.Role
import oo.assistant.llm.ToolCall
import oo.assistant.sandbox.ToolInputException
import oo.assistant.settings.CacheMode
import oo.assistant.tools.RunSubagentsTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolRegistry
import oo.assistant.ui.ReportExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SubagentsTest {

    private fun args(vararg tasks: JsonObject) = buildJsonObject { put("tasks", JsonArray(tasks.toList())) }

    private fun task(title: String? = "Preise", kind: String? = "investigate", instructions: String? = "Prüfe X", focus: String? = null) =
        buildJsonObject {
            title?.let { put("title", it) }
            kind?.let { put("kind", it) }
            instructions?.let { put("instructions", it) }
            focus?.let { put("focus", it) }
        }

    // ------------------------------------------------------------ Aufgaben

    @Test
    fun `tasks are parsed with defaults`() {
        val tasks = SubagentTask.parseAll(args(
            task(focus = " src/Cart.php:10 "),
            task(title = " ", kind = null, instructions = "  Prüfe Y  "),
            task(title = "Webhook", kind = "VERIFY"),
        ))
        assertEquals(3, tasks.size)
        assertEquals(SubagentTask("Preise", SubagentTask.Kind.INVESTIGATE, "Prüfe X", "src/Cart.php:10"), tasks[0])
        assertEquals("Aufgabe 2", tasks[1].title)
        assertEquals(SubagentTask.Kind.INVESTIGATE, tasks[1].kind)
        assertEquals("Prüfe Y", tasks[1].instructions)
        assertNull(tasks[1].focus)
        assertEquals(SubagentTask.Kind.VERIFY, tasks[2].kind)
    }

    @Test
    fun `invalid task input is rejected`() {
        assertThrows(ToolInputException::class.java) { SubagentTask.parseAll(buildJsonObject {}) }
        assertThrows(ToolInputException::class.java) { SubagentTask.parseAll(args()) }
        assertThrows(ToolInputException::class.java) { SubagentTask.parseAll(args(task(instructions = " "))) }
        assertThrows(ToolInputException::class.java) { SubagentTask.parseAll(args(task(kind = "fix"))) }
        val tooMany = Array(SubagentTask.MAX_TASKS + 1) { task() }
        assertThrows(ToolInputException::class.java) { SubagentTask.parseAll(args(*tooMany)) }
    }

    @Test
    fun `implement tasks carry write scope, model and reasoning`() {
        val tasks = SubagentTask.parseAll(args(
            buildJsonObject {
                put("title", "Warenkorb"); put("kind", "implement"); put("instructions", "Baue X")
                put("write_scope", buildJsonArray { add(JsonPrimitive("src/Cart/")); add(JsonPrimitive(" tests/CartTest.php ")) })
                put("model", "Sonnet 5.5"); put("reasoning_effort", "HIGH")
            },
            buildJsonObject {
                put("title", "Prüfen"); put("kind", "verify"); put("instructions", "Prüfe X")
                put("write_scope", buildJsonArray { add(JsonPrimitive("src/")) }); put("reasoning_effort", "default")
            },
        ))
        assertEquals(SubagentTask.Kind.IMPLEMENT, tasks[0].kind)
        assertEquals(listOf("src/Cart/", "tests/CartTest.php"), tasks[0].writeScope)
        assertEquals("Sonnet 5.5", tasks[0].model)
        assertEquals(oo.assistant.llm.ReasoningEffort.HIGH, tasks[0].reasoning)
        // Schreibbereich nur für Umsetzungen
        assertEquals(emptyList<String>(), tasks[1].writeScope)
        assertEquals(oo.assistant.llm.ReasoningEffort.DEFAULT, tasks[1].reasoning)
        assertNull(tasks[1].model)
    }

    @Test
    fun `implement tasks need a narrow write scope`() {
        fun implement(vararg scope: String) = args(buildJsonObject {
            put("kind", "implement"); put("instructions", "x")
            if (scope.isNotEmpty()) put("write_scope", buildJsonArray { scope.forEach { add(JsonPrimitive(it)) } })
        })
        for (bad in listOf(emptyArray(), arrayOf(" "), arrayOf("**"), arrayOf("."), arrayOf("**/*.php"), arrayOf("src/../config/"),
            arrayOf("C:/x"), arrayOf("!src/"))) {
            assertThrows(bad.joinToString(), ToolInputException::class.java) { SubagentTask.parseAll(implement(*bad)) }
        }
        assertEquals(listOf("src/*.php"), SubagentTask.parseAll(implement("src/*.php")).single().writeScope)
        assertThrows(ToolInputException::class.java) {
            SubagentTask.parseAll(args(buildJsonObject { put("instructions", "x"); put("reasoning_effort", "turbo") }))
        }
    }

    @Test
    fun `write scope allows only its own paths`() {
        val scope = oo.assistant.sandbox.WriteScope(listOf("src/Checkout/", "./tests/CartTest.php", "/src/**/Payment*.php", "Cart.php"))
        assertTrue(scope.allows("src/Checkout/Cart.php"))
        assertTrue(scope.allows("src/checkout/sub/New.php"))
        assertTrue(scope.allows("tests/CartTest.php"))
        assertTrue(scope.allows("src/Order/Payment/PaymentService.php"))
        // Verankert: „Cart.php“ meint nur die Datei im Root, nicht jede gleichnamige
        assertTrue(scope.allows("Cart.php"))
        assertFalse(scope.allows("src/Order/Cart.php"))
        assertFalse(scope.allows("src/Checkout2/Cart.php"))
        assertFalse(scope.allows("src/Checkout"))
        assertFalse(scope.allows("tests/OrderTest.php"))
        assertFalse(scope.allows("config/services.yaml"))
    }

    @Test
    fun `overlapping write scopes are detected conservatively`() {
        fun scope(vararg p: String) = oo.assistant.sandbox.WriteScope(p.toList())
        assertTrue(scope("src/Checkout/").overlaps(scope("src/Checkout/Cart.php")))
        assertTrue(scope("src/*.php").overlaps(scope("src/Checkout/")))
        assertTrue(scope("SRC/Order/").overlaps(scope("src/order/x.php")))
        assertFalse(scope("src/Checkout/").overlaps(scope("src/Order/", "tests/OrderTest.php")))
        assertFalse(scope("src/Checkout/").overlaps(scope("src/CheckoutLegacy/")))
        val plans = listOf(
            SubagentPlan("m", oo.assistant.llm.ReasoningEffort.DEFAULT, 10, scope("src/A/")),
            SubagentPlan("m", oo.assistant.llm.ReasoningEffort.DEFAULT, 10, null),
            SubagentPlan("m", oo.assistant.llm.ReasoningEffort.DEFAULT, 10, scope("src/B/")),
            SubagentPlan("m", oo.assistant.llm.ReasoningEffort.DEFAULT, 10, scope("src/A/x.php", "src/B/y.php")),
        )
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(0, 2)), plans.indices.map { SubagentLauncher.dependencies(plans, it) })
        assertEquals("m · Hoch", plans[0].copy(reasoning = oo.assistant.llm.ReasoningEffort.HIGH).detail)
    }

    @Test
    fun `model names are resolved against the proxy catalog`() {
        val models = listOf("claude-sonnet-5-5", "claude-sonnet-5-5-20261001", "anthropic/claude-haiku-5-5", "gpt-5.2", "gpt-5.2-codex")
        fun resolve(raw: String) = oo.assistant.llm.ModelNames.resolve(raw, models)
        assertEquals(oo.assistant.llm.ModelNames.Resolution.Found("claude-sonnet-5-5"), resolve("Sonnet 5.5"))
        assertEquals(oo.assistant.llm.ModelNames.Resolution.Found("anthropic/claude-haiku-5-5"), resolve("haiku 5.5"))
        assertEquals(oo.assistant.llm.ModelNames.Resolution.Found("gpt-5.2-codex"), resolve("GPT-5.2-CODEX"))
        assertEquals(oo.assistant.llm.ModelNames.Resolution.Found("gpt-5.2"), resolve("gpt 5.2"))
        val unknown = resolve("opus") as oo.assistant.llm.ModelNames.Resolution.Failed
        assertTrue(unknown.message, unknown.message.contains("claude-sonnet-5-5"))
        val ambiguous = resolve("5.5") as oo.assistant.llm.ModelNames.Resolution.Failed
        assertTrue(ambiguous.message, ambiguous.message.contains("nicht eindeutig"))
        // Ohne geladenen Katalog: unverändert (der Proxy meldet Fehler selbst)
        assertEquals(oo.assistant.llm.ModelNames.Resolution.Found("x"), oo.assistant.llm.ModelNames.resolve(" x ", emptyList()))
    }

    @Test
    fun `implement brief states the write scope and the report sections`() {
        val task = SubagentTask("Warenkorb", SubagentTask.Kind.IMPLEMENT, "Baue X", writeScope = listOf("src/Cart/", "tests/Cart/"))
        val brief = Prompts.subagentBrief(task, 1, 2, 60)
        assertTrue(brief, brief.contains("Write scope: src/Cart/, tests/Cart/"))
        assertTrue(brief, brief.contains("ORCHESTRATE"))
        assertTrue(brief, brief.contains("## Offene Punkte"))
        assertTrue(brief, brief.contains("## Folgefehler außerhalb des Bereichs"))
        assertFalse(brief, brief.contains("Write tools are unavailable"))
        assertTrue(Prompts.subagentWrapUp(SubagentTask.Kind.IMPLEMENT).contains("Offene Punkte"))
        assertEquals(Prompts.SUBAGENT_WRAP_UP, Prompts.subagentWrapUp(SubagentTask.Kind.VERIFY))
        val report = SubagentReports.format(listOf(SubagentResult(task, "ok", true, 2, changedFiles = listOf("src/Cart/A.php (+3 −1)"))))
        assertTrue(report, report.contains("Changed files: src/Cart/A.php (+3 −1)"))
    }

    // ------------------------------------------------------------ Ergebnisse

    private val investigate = SubagentTask("Preise", SubagentTask.Kind.INVESTIGATE, "x")

    @Test
    fun `final answer without tool calls is a complete report`() {
        val conv = Conversation().apply {
            messages += ChatMessage(Role.USER, content = "brief")
            messages += ChatMessage(Role.ASSISTANT, content = "Ich schaue nach.", toolCalls = listOf(ToolCall("1", "read_file", "{}")))
            messages += ChatMessage(Role.TOOL, content = "…", toolCallId = "1")
            messages += ChatMessage(Role.ASSISTANT, content = "## Ergebnis\nAlles gut.")
        }
        val result = SubagentResult.of(investigate, conv, 1)
        assertTrue(result.complete)
        assertFalse(result.failed)
        assertEquals("## Ergebnis\nAlles gut.", result.report)
    }

    @Test
    fun `run without final answer keeps last text and notes`() {
        val conv = Conversation().apply {
            messages += ChatMessage(Role.USER, content = "brief")
            messages += ChatMessage(Role.ASSISTANT, content = "Zwischenstand", toolCalls = listOf(ToolCall("1", "read_file", "{}")))
            messages += ChatMessage(Role.TOOL, content = "Nicht ausgeführt", toolCallId = "1")
            messages += ChatMessage(Role.NOTICE, content = "Schrittbudget erschöpft", isError = true)
        }
        val result = SubagentResult.of(investigate, conv, 7)
        assertFalse(result.complete)
        assertFalse(result.failed)
        assertEquals("Zwischenstand", result.report)
        assertEquals(listOf("Schrittbudget erschöpft"), result.notes)

        val empty = SubagentResult.of(investigate, Conversation().apply {
            messages += ChatMessage(Role.NOTICE, content = "LiteLLM: 429", isError = true)
        }, 0)
        assertTrue(empty.failed)
    }

    @Test
    fun `reports are formatted per task within the budget`() {
        val long = "x".repeat(SubagentReports.BUDGET)
        val results = listOf(
            SubagentResult(investigate, "## Ergebnis\nkurz", complete = true, toolCalls = 3),
            SubagentResult(investigate.copy(title = "Lang"), long, complete = false, toolCalls = 30, notes = listOf("Budget")),
            SubagentResult(investigate.copy(title = "Kaputt", kind = SubagentTask.Kind.VERIFY), null, complete = false, toolCalls = 0),
        )
        val text = SubagentReports.format(results)
        assertTrue(text, text.contains("## Subagent 1/3: Preise (investigate, 3 tool calls)\n## Ergebnis\nkurz"))
        assertTrue(text, text.contains("## Subagent 2/3: Lang (investigate, 30 tool calls, INCOMPLETE)"))
        assertTrue(text, text.contains("Notes: Budget"))
        assertTrue(text, text.contains("## Subagent 3/3: Kaputt (verify, 0 tool calls)\nNo report."))
        assertTrue(text.length < SubagentReports.BUDGET)
        assertEquals("1/3 vollständig", SubagentReports.summary(results))
        assertEquals("1 Berichte", SubagentReports.summary(results.take(1)))
    }

    @Test
    fun `progress shows the state of each subagent with its running time`() {
        val published = mutableListOf<Pair<String, List<SubagentStatus>>>()
        var now = 1_000_000L
        val progress = SubagentProgressTracker(listOf(investigate, investigate.copy(title = "Webhook", kind = SubagentTask.Kind.VERIFY)), { now }) { s, a -> published += s to a }
        progress.started(0)
        now += 5_000
        progress.toolStarted(0, "find_usages calculateTotal")
        progress.toolFinished(0)
        val (summary, agents) = published.last()
        assertEquals("0/2 fertig · 1 Tool-Aufrufe · 5 s", summary)
        assertEquals(SubagentStatus("läuft", running = true, toolCalls = 1, elapsedMs = 5_000, action = "find_usages calculateTotal"), agents[0])
        assertEquals("läuft · 1 Tool-Aufruf · 5 s", agents[0].text)
        assertEquals("wartet · 0 Tool-Aufrufe", agents[1].text)
        // Ohne Ereignis läuft die Zeit beim nächsten publish() weiter
        now += 60_000
        progress.publish()
        assertEquals("läuft · 1 Tool-Aufruf · 1 min 5 s", published.last().second[0].text)
        progress.finished(0, SubagentResult(investigate, "ok", complete = true, toolCalls = 1))
        assertEquals(65_000L, progress.elapsed(0))
        progress.finished(1, null)
        // Danach bleibt die Gesamtdauer stehen
        now += 30_000
        progress.publish()
        assertEquals("2/2 fertig · 1 Tool-Aufrufe · 1 min 5 s", published.last().first)
        assertEquals(listOf("fertig · 1 Tool-Aufruf · 1 min 5 s", "abgebrochen · 0 Tool-Aufrufe"), published.last().second.map { it.text })
        assertTrue(published.last().second.none { it.running || it.action != null })
    }

    @Test
    fun `transcript for display drops the brief and shortens tool results`() {
        val brief = ChatMessage(Role.USER, content = "brief")
        val wrapUp = ChatMessage(Role.USER, content = "wrap up", runId = 1)
        val tool = ChatMessage(Role.TOOL, content = "x".repeat(SubagentTranscripts.MAX_TOOL_TEXT + 10), toolCallId = "c", runId = 1)
        assertEquals(null, SubagentTranscripts.display(brief))
        assertEquals(Role.NOTICE, SubagentTranscripts.display(wrapUp)!!.role)
        assertTrue(SubagentTranscripts.display(tool)!!.content!!.length < SubagentTranscripts.MAX_TOOL_TEXT + 40)
        val conv = Conversation().apply {
            messages += brief
            messages += ChatMessage(Role.ASSISTANT, content = "## Bericht", runId = 1)
        }
        val transcript = SubagentResult.of(investigate, conv, 0, 1_000).transcript()
        assertEquals("fertig", transcript.state)
        assertEquals(listOf(Role.ASSISTANT), transcript.messages.map { it.role })
    }

    @Test
    fun `report summary with duration can be restored from the stored text`() {
        val results = listOf(
            SubagentResult(investigate, "ok", complete = true, toolCalls = 3, durationMs = 83_000),
            SubagentResult(investigate.copy(title = "Lang"), "teil", complete = false, toolCalls = 30),
            SubagentResult(investigate.copy(title = "Kaputt"), null, complete = false, toolCalls = 0),
        )
        val text = SubagentReports.format(results)
        assertTrue(text, text.contains("## Subagent 1/3: Preise (investigate, 3 tool calls, 1 min 23 s)"))
        assertEquals("1/3 vollständig · 2 min", SubagentReports.summary(results, 120_000))
        assertEquals("1/3 vollständig · 2 min", SubagentReports.summaryOf(text, 120_000))
        // So speichert ihn der Agent im Verlauf
        assertEquals("1/3 vollständig · 2 min", SubagentReports.summaryOf("[#12] $text", 120_000))
        assertEquals("1 Berichte · 5 s", SubagentReports.summaryOf(SubagentReports.format(results.take(1)), 5_000))
        assertEquals(null, SubagentReports.summaryOf("run_subagents ist hier nicht verfügbar.", 1_000))
    }

    // ------------------------------------------------------------ Prompts

    @Test
    fun `subagent brief carries task, budget and the right answer format`() {
        val brief = Prompts.subagentBrief(investigate.copy(focus = "src/Cart.php:10"), 2, 4, 30)
        assertTrue(brief, brief.startsWith("<context>\nmode: SUBAGENT"))
        assertTrue(brief, brief.contains("# Task 2/4: Preise\nKind: investigate\nStart with: src/Cart.php:10\n\nx\n"))
        assertTrue(brief, brief.contains("about 30 tool steps"))
        assertTrue(brief, brief.contains("## Befunde"))
        assertFalse(brief, brief.contains("## Urteil"))

        val verify = Prompts.subagentBrief(investigate.copy(kind = SubagentTask.Kind.VERIFY), 1, 1, 30)
        assertTrue(verify, verify.contains("REFUTE"))
        assertTrue(verify, verify.contains("## Urteil: bestätigt | widerlegt | unklar"))
        assertFalse(verify, verify.contains("Start with:"))
    }

    @Test
    fun `analyze mode is described in the static system prompt`() {
        assertTrue(Prompts.modeInstruction(ChatMode.ANALYZE).startsWith("ANALYZE"))
        assertTrue(Prompts.SYSTEM.contains("# Analysis workflow (ANALYZE mode)"))
        assertTrue(Prompts.SYSTEM.contains("- SUBAGENT:"))
        assertEquals(setOf(ToolAccess.READ, ToolAccess.DELEGATE), ChatMode.ANALYZE.allowed)
        assertEquals(setOf(ToolAccess.READ, ToolAccess.WRITE, ToolAccess.DELEGATE), ChatMode.ORCHESTRATE.allowed)
        // Nur Analyse- und Orchestrator-Modus dürfen Sub-Agenten starten
        ChatMode.entries.filter { it != ChatMode.ANALYZE && it != ChatMode.ORCHESTRATE }
            .forEach { assertFalse(it.name, ToolAccess.DELEGATE in it.allowed) }
        assertTrue(Prompts.SYSTEM.contains("# Orchestration workflow (ORCHESTRATE mode)"))
        assertTrue(Prompts.modeInstruction(ChatMode.ORCHESTRATE).startsWith("ORCHESTRATE"))
    }

    @Test
    fun `delegate tool is marked in its definition`() {
        val definition = ToolRegistry.definitions(listOf(RunSubagentsTool())).single().jsonObject["function"]!!.jsonObject
        assertEquals("run_subagents", definition["name"]!!.jsonPrimitive.content)
        assertTrue(definition["description"]!!.jsonPrimitive.content.endsWith("[Analyze and Orchestrate mode only]"))
        val required = definition["parameters"]!!.jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("tasks"), required)
    }

    @Test
    fun `tool choice and cache key are passed through`() {
        val conv = Conversation(id = "sub").apply { messages += ChatMessage(Role.USER, content = "x") }
        val tools = buildJsonArray { add(buildJsonObject { put("type", "function") }) }
        val body = PromptBuilder(CacheMode.OPENAI, longTtl = false).build(conv, "m", tools, 100, null, toolChoice = "none", cacheKey = "parent").body
        assertEquals("none", body["tool_choice"]!!.jsonPrimitive.content)
        assertEquals("oo-parent", body["prompt_cache_key"]!!.jsonPrimitive.content)
        val normal = PromptBuilder(CacheMode.OPENAI, longTtl = false).build(conv, "m", tools, 100, null).body
        assertEquals("auto", normal["tool_choice"]!!.jsonPrimitive.content)
        assertEquals("oo-sub", normal["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `audit command and prompt files can use analyze mode`() {
        assertEquals(ChatMode.ANALYZE, PromptLibrary.AUDIT.mode)
        assertTrue(PromptLibrary.BUILTIN.contains(PromptLibrary.AUDIT))
        val profile = PromptLibrary.parse("checkout-audit.md", "---\ndescription: Checkout\nmode: analyze\n---\nPrüfe den Checkout.", oo.assistant.chat.PromptCommand.Source.PROJECT)!!
        assertEquals(ChatMode.ANALYZE, profile.mode)
        assertEquals(ChatMode.ANALYZE, PromptLibrary.parse("a.md", "---\nmode: Analyse\n---\nText", oo.assistant.chat.PromptCommand.Source.USER)!!.mode)
        // Vorlage: Modus-Hinweis als Kommentarzeile, der Wert selbst bleibt gültig
        assertEquals(ChatMode.ASK, PromptLibrary.parse("t.md", PromptLibrary.template("t"), oo.assistant.chat.PromptCommand.Source.PROJECT)!!.mode)
    }

    @Test
    fun `report file name uses date and topic`() {
        val date = LocalDate.of(2026, 12, 13)
        assertEquals("Analyse-2026-12-13-checkout-prozess-zahlungsfluesse.md",
            ReportExport.fileName("# Analyse: Checkout-Prozess & Zahlungsflüsse\n\n## Zusammenfassung", date))
        assertEquals("Analyse-2026-12-13.md", ReportExport.fileName("Kein Titel", date))
    }
}
