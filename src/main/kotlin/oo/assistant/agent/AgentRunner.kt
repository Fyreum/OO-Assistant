package oo.assistant.agent

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import oo.assistant.changes.ChangeTracker
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.ImageRef
import oo.assistant.chat.ImageStore
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.Role
import oo.assistant.chat.UserQuestion
import oo.assistant.mcp.McpManager
import oo.assistant.mcp.McpSettings
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.LlmException
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.ModelInfo
import oo.assistant.llm.ReasoningSupport
import oo.assistant.llm.StreamAccumulator
import oo.assistant.llm.ThinkingClock
import oo.assistant.llm.ToolCall
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.sandbox.ToolInputException
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolRegistry
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport

/** Schnittstelle zum ChatService (Verlauf + UI-Ereignisse). */
interface RunHost {
    fun append(message: ChatMessage)
    fun emit(event: AgentEvent)
    fun persist()
    /** Zeigt Rückfragen an und wartet auf die Antwort (abbrechbar). */
    suspend fun askUser(questions: List<UserQuestion>): QuestionResponse
}

/** Abweichungen eines Laufs vom normalen Chat (Sub-Agenten, Tests). */
data class RunOptions(
    /** Schrittlimit; `null` = Einstellung „Max. Schritte pro Lauf“. */
    val maxIterations: Int? = null,
    /**
     * Am Schrittlimit nicht einfach anhalten, sondern diese Nachricht senden und eine Abschlussantwort ohne Tools
     * erzwingen (`tool_choice: none`) – für Sub-Agenten, die immer einen Bericht liefern sollen.
     */
    val wrapUpPrompt: String? = null,
    /** Schlüssel für den OpenAI-Prompt-Cache; `null` = ID des Chats. */
    val cacheKey: String? = null,
    /** Darf dieser Lauf Sub-Agenten starten (nur der Haupt-Agent, nie ein Sub-Agent selbst). */
    val allowSubagents: Boolean = true,
    /** Änderungen für das Review abschließen (Sub-Agenten ändern nichts). */
    val trackChanges: Boolean = true,
    /** Nur für Tests: eigener Client statt der gespeicherten Zugangsdaten. */
    val clientFactory: (() -> LiteLlmClient)? = null,
    /** Schreibbereich (umsetzender Sub-Agent): Schreibzugriffe außerhalb werden abgelehnt. */
    val writeScope: oo.assistant.sandbox.WriteScope? = null,
    /**
     * Laufnummer und Chat, unter denen Änderungen verbucht werden (Review, Local History, Undo-Gruppe) – Sub-Agenten
     * nutzen die des Orchestrators, damit ein Lauf ein Undo-Schritt bleibt. `null` = dieser Lauf.
     */
    val changeRunId: Int? = null,
    val changeConversationId: String? = null,
    /** Urheber der Änderungen für Review und Bestätigungsdialoge (Titel des Sub-Agenten). */
    val changeLabel: String? = null,
    /** Vor jeder angemeldeten Änderung: relativer Pfad und Inhalt davor (Sub-Agenten zählen so ihre Dateien). */
    val onWrite: ((String, String?) -> Unit)? = null,
)

/**
 * Agenten-Schleife: LLM ↔ Tools, bis das Modell ohne Tool-Calls antwortet, das Iterationslimit
 * erreicht ist oder der Nutzer abbricht.
 */
class AgentRunner(
    private val project: Project,
    private val conversation: Conversation,
    private val mode: ChatMode,
    private val model: String,
    private val readCache: ReadCache,
    private val host: RunHost,
    private val options: RunOptions = RunOptions(),
) {
    private val settings = AssistantSettings.get()
    private val catalog = ModelCatalog.get()
    private var previousBreakpoint: Int? = null
    /** Client des laufenden Laufs – Sub-Agenten verwenden ihn mit. */
    private var client: LiteLlmClient? = null
    /** Verläufe abgebrochener `run_subagents`-Aufrufe (Call-ID) – werden mit der Abbruch-Antwort gespeichert. */
    private val abortedSubagents = java.util.concurrent.ConcurrentHashMap<String, List<oo.assistant.chat.SubagentTranscript>>()

    suspend fun run() {
        val runId = ++conversation.runCounter
        val client = options.clientFactory?.invoke() ?: withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
        this.client = client
        // MCP-Tools sollen schon im ersten Lauf nach dem IDE-Start dabei sein (kurz auf die Verbindung warten)
        if (McpSettings.servers().any { it.enabled }) McpManager.get().awaitReady(MCP_WAIT_MS)
        val tools = ToolRegistry.tools(project)
        val toolsByName = tools.associateBy { it.name }
        val toolDefinitions = ToolRegistry.definitions(tools)
        val maxInput = catalog.maxInputTokens(model)
        val info = catalog.info(model)
        val cacheMode = PromptBuilder.effectiveCacheMode(settings.cacheMode, model, info?.provider)
        val anthropic = PromptBuilder.isAnthropic(info?.underlyingModel ?: model, info?.provider)
        // Bilder nur an Modelle, die laut Katalog keine Absage erteilen (unbekannt = senden)
        val images: ((ImageRef) -> String?)? =
            if (info?.supportsVision == false) null else { ref -> ImageStore.dataUrl(project, ref) }
        val builder = PromptBuilder(cacheMode, settings.anthropicLongCacheTtl, sendThinking = anthropic, images = images)
        // Gewählte Stufe nur senden, wenn das Modell sie (laut geladenem Katalog) kann
        val reasoningEffort = conversation.reasoningEffort
            .takeIf { catalog.models.isEmpty() || it in ReasoningSupport.levels(model, info) }
            ?.apiValue
        val thinkingExpected = ReasoningSupport.expectsThinking(model, info, reasoningEffort)
        val changes = ChangeTracker.get(project)
        val sandbox = ProjectSandbox.get(project)
        // Regeln mit Dateimuster: einmal pro Lauf laden (der Agent kann .oo-assistant/ nicht ändern)
        val fileRules = RulesLoader.load(project).scoped.filter { it.apply == RuleApply.FILES }
        var pendingCalls: List<ToolCall> = emptyList()
        val overhead = ContextManager.overheadTokens(conversation.frozenContext, toolDefinitions)
        val maxOutput = catalog.maxOutputTokens(model)
        val window = ContextManager.Window(maxInput, maxOutput)
        var compactionFailures = 0
        var overflowRetried = false
        val maxIterations = options.maxIterations ?: settings.maxIterations
        /** Schrittlimit erreicht, Abschlussantwort ohne Tools angefordert ([RunOptions.wrapUpPrompt]). */
        var wrappingUp = false

        suspend fun compactNow(): Boolean {
            val done = ContextManager.runCompaction(conversation, host, client, model, overhead, manual = false, runId = runId) != null
            if (done) {
                readCache.clear()
                previousBreakpoint = null
                compactionFailures = 0
            } else {
                compactionFailures++
            }
            return done
        }

        try {
            var iteration = 0
            while (true) {
                iteration++
                if (iteration > maxIterations && !wrappingUp) {
                    val wrapUp = options.wrapUpPrompt
                    if (wrapUp == null) {
                        host.append(ChatMessage(Role.NOTICE, content = "Maximale Anzahl Agenten-Schritte ($maxIterations) erreicht. Mit „Weiter“ fortsetzen.", runId = runId, continueHint = true))
                        break
                    }
                    wrappingUp = true
                    host.append(ChatMessage(Role.USER, content = wrapUp, runId = runId))
                }
                if (settings.autoCompact && compactionFailures < ContextManager.MAX_CONSECUTIVE_FAILURES &&
                    ContextManager.needsCompaction(conversation, window, settings.compactionThresholdPercent, overhead)
                ) {
                    if (!compactNow() && compactionFailures >= ContextManager.MAX_CONSECUTIVE_FAILURES) {
                        host.append(ChatMessage(Role.NOTICE, content = "Automatische Komprimierung für diesen Lauf ausgesetzt (wiederholt fehlgeschlagen).", runId = runId, isError = true))
                    }
                }

                val built = builder.build(
                    conversation, model, toolDefinitions, maxOutput, previousBreakpoint, reasoningEffort,
                    toolChoice = if (wrappingUp) "none" else "auto",
                    cacheKey = options.cacheKey ?: conversation.id,
                )
                host.emit(AgentEvent.StreamStarted(thinkingExpected))
                val streamed = StringBuilder()
                val reasoning = StringBuilder()
                val clock = ThinkingClock()
                // Gedrosselt: jedes Event kopiert den Gesamttext und landet im EDT – pro Delta wäre das O(n²)
                var lastEmitNanos = System.nanoTime() - STREAM_EMIT_INTERVAL_NANOS
                var emittedLength = 0
                var emittedPhase = clock.phase(thinkingExpected)
                fun emitDelta() {
                    lastEmitNanos = System.nanoTime()
                    emittedLength = streamed.length + reasoning.length
                    emittedPhase = clock.phase(thinkingExpected)
                    host.emit(AgentEvent.StreamDelta(streamed.toString(), reasoning.toString(), emittedPhase))
                }
                fun emitThrottled() {
                    if (System.nanoTime() - lastEmitNanos >= STREAM_EMIT_INTERVAL_NANOS) emitDelta()
                }
                val result = try {
                    client.streamChat(
                        thinkingDisplay(built.body, info, reasoningEffort),
                        onReasoningDelta = { delta ->
                            reasoning.append(delta)
                            emitThrottled()
                        },
                        onActivity = { activity ->
                            clock.on(activity)
                            // Beginn und Ende des Nachdenkens sofort melden – ein Tool-Aufruf liefert sonst kein Delta
                            if (clock.phase(thinkingExpected) != emittedPhase) emitDelta()
                        },
                    ) { delta ->
                        streamed.append(delta)
                        emitThrottled()
                    }
                } catch (e: LlmException) {
                    // Reaktiv (wie Codex/Claude Code): Kontext übergelaufen → einmal komprimieren und erneut senden
                    if (overflowRetried || streamed.isNotEmpty() || !ContextManager.isContextOverflow(e)) throw e
                    overflowRetried = true
                    LOG.info("Kontextüberlauf gemeldet – komprimiere und wiederhole: ${e.message}")
                    if (!compactNow()) throw e
                    iteration--
                    continue
                }
                val reasoningMs = if (result.thought) clock.elapsedMs else null
                overflowRetried = false
                // Endstand nachreichen, falls das letzte Delta in die Drosselung fiel
                if (streamed.length + reasoning.length != emittedLength) emitDelta()
                previousBreakpoint = built.lastMessageIndex
                // Am Ausgabelimit abgeschnittene Tool-Calls: nicht ausführen und durch "{}" ersetzen,
                // damit der Verlauf beim nächsten Request gültiges JSON enthält
                val outputLimitHit = result.finishReason == "length"
                val truncatedIds = if (outputLimitHit) {
                    result.toolCalls.filterNot { isCompleteArguments(it.arguments) }.map { it.id }.toSet()
                } else {
                    emptySet()
                }
                val toolCalls = result.toolCalls.map { if (it.id in truncatedIds) it.copy(arguments = "{}") else it }
                if (truncatedIds.isNotEmpty()) LOG.info("Ausgabelimit ($maxOutput) erreicht, ${truncatedIds.size} Tool-Call(s) abgeschnitten")
                val assistant = ChatMessage(
                    Role.ASSISTANT, content = result.content, toolCalls = toolCalls, runId = runId, mode = mode,
                    thinkingBlocks = result.thinkingBlocks,
                    reasoning = result.reasoning.takeIf { it.isNotBlank() },
                    reasoningMs = reasoningMs,
                )
                pendingCalls = toolCalls
                host.append(assistant)
                result.usage?.let { usage ->
                    conversation.usage = conversation.usage + usage
                    conversation.lastPromptTokens = usage.promptTokens + usage.completionTokens
                    conversation.lastPromptMessageCount = conversation.messages.size
                    host.emit(AgentEvent.UsageUpdated(usage, conversation.lastPromptTokens, maxInput))
                }

                if (toolCalls.isEmpty()) {
                    if (outputLimitHit) {
                        host.append(ChatMessage(Role.NOTICE, content = "Antwort wurde wegen des Ausgabelimits abgeschnitten. Mit „Weiter“ fortsetzen.", runId = runId, continueHint = true))
                    }
                    break
                }
                if (wrappingUp) {
                    // Trotz tool_choice "none" Tool-Aufrufe: nicht mehr ausführen, Lauf beenden
                    answerPending(toolCalls, runId, "Nicht ausgeführt: Schrittbudget erschöpft.")
                    pendingCalls = emptyList()
                    host.append(ChatMessage(Role.NOTICE, content = "Schrittbudget erschöpft, keine Abschlussantwort erhalten.", runId = runId, isError = true))
                    break
                }

                val results = executeToolCalls(toolCalls, toolsByName, runId, changes, sandbox, truncatedIds, maxOutput)
                val injected = if (fileRules.isEmpty()) mutableSetOf() else RuleInjection.injectedNames(conversation).toMutableSet()
                for ((call, toolResult) in results) {
                    val rules = if (fileRules.isEmpty() || toolResult.isError) "" else rulesFor(call, fileRules, injected, sandbox)
                    host.append(ChatMessage(
                        Role.TOOL, content = toolResult.text + rules, toolCallId = call.id, toolName = call.name,
                        isError = toolResult.isError, runId = runId, subagents = toolResult.subagents,
                    ))
                }
                pendingCalls = emptyList()
                host.persist()
            }
        } catch (e: CancellationException) {
            answerPending(pendingCalls, runId, "Abgebrochen durch Nutzer.")
            host.append(ChatMessage(Role.NOTICE, content = "Abgebrochen.", runId = runId))
            throw e
        } catch (e: LlmException) {
            answerPending(pendingCalls, runId, "Nicht ausgeführt.")
            host.append(ChatMessage(Role.NOTICE, content = e.message, runId = runId, isError = true))
        } catch (e: Exception) {
            LOG.warn("Agentenlauf fehlgeschlagen", e)
            answerPending(pendingCalls, runId, "Nicht ausgeführt.")
            host.append(ChatMessage(Role.NOTICE, content = "Interner Fehler: ${e.message ?: e.javaClass.simpleName}", runId = runId, isError = true))
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                if (options.trackChanges) changes.finishRun()
                host.persist()
            }
        }
    }

    /**
     * Fordert bei Claude-Modellen, die den Gedankengang sonst weglassen, dessen Zusammenfassung an
     * (Einstellung „Anthropic: Gedankengang anfordern“). Denkt das Modell mit der gewählten Stufe gar nicht nach,
     * bleibt die Anfrage unverändert (siehe [ReasoningSupport.requestsThinkingSummary]).
     */
    private fun thinkingDisplay(body: JsonObject, info: ModelInfo?, reasoningEffort: String?): JsonObject {
        if (!settings.requestThinkingSummary || "thinking" in body) return body
        if (!ReasoningSupport.requestsThinkingSummary(model, info, reasoningEffort)) return body
        return JsonObject(body + ("thinking" to kotlinx.serialization.json.buildJsonObject {
            put("type", kotlinx.serialization.json.JsonPrimitive("adaptive"))
            put("display", kotlinx.serialization.json.JsonPrimitive("summarized"))
        }))
    }

    private fun answerPending(calls: List<ToolCall>, runId: Int, text: String) {
        if (calls.isEmpty()) return
        val answered = conversation.messages.filter { it.role == Role.TOOL }.mapNotNull { it.toolCallId }.toSet()
        for (call in calls) {
            if (call.id !in answered) {
                host.append(ChatMessage(
                    Role.TOOL, content = text, toolCallId = call.id, toolName = call.name, isError = true, runId = runId,
                    subagents = abortedSubagents.remove(call.id).orEmpty(),
                ))
            }
        }
    }

    /** Aufeinanderfolgende lesende Calls laufen parallel, schreibende strikt sequenziell. */
    private suspend fun executeToolCalls(
        calls: List<ToolCall>,
        tools: Map<String, AgentTool>,
        runId: Int,
        changes: ChangeTracker,
        sandbox: ProjectSandbox,
        truncatedIds: Set<String>,
        maxOutput: Int,
    ): List<Pair<ToolCall, ToolResult>> {
        val baseNumber = conversation.messages.count { it.role == Role.TOOL }
        val numbered = calls.mapIndexed { i, c -> Triple(c, baseNumber + i + 1, tools[c.name]) }
        val results = arrayOfNulls<ToolResult>(calls.size)
        var i = 0
        while (i < numbered.size) {
            val (call, number, tool) = numbered[i]
            if (call.id in truncatedIds) {
                results[i] = finish(call, number, ToolResult.error(
                    "Nicht ausgeführt: Deine Antwort wurde am Ausgabelimit ($maxOutput Tokens) abgeschnitten, " +
                        "die Argumente dieses Aufrufs sind unvollständig. Teile die Änderung auf mehrere kleinere Aufrufe auf " +
                        "(z. B. mehrere edit_file mit kurzen Ausschnitten statt write_file mit der ganzen Datei) und " +
                        "schreibe weniger Text vor den Tool-Aufrufen.",
                ))
                i++
            } else if (tool != null && tool.access == ToolAccess.READ) {
                var j = i
                while (j < numbered.size && numbered[j].third?.access == ToolAccess.READ && numbered[j].first.id !in truncatedIds) j++
                val batch = (i until j).toList()
                coroutineScope {
                    batch.map { idx ->
                        async { results[idx] = executeOne(numbered[idx].first, numbered[idx].second, numbered[idx].third, runId, changes, sandbox) }
                    }.awaitAll()
                }
                i = j
            } else {
                results[i] = executeOne(numbered[i].first, numbered[i].second, tool, runId, changes, sandbox)
                i++
            }
        }
        return calls.indices.map { calls[it] to results[it]!! }
    }

    private suspend fun executeOne(
        call: ToolCall,
        number: Int,
        tool: AgentTool?,
        runId: Int,
        changes: ChangeTracker,
        sandbox: ProjectSandbox,
    ): ToolResult {
        val args: JsonObject = try {
            StreamAccumulator.json.parseToJsonElement(call.arguments.ifBlank { "{}" }).jsonObject
        } catch (e: Exception) {
            return finish(call, number, ToolResult.error("Ungültige JSON-Argumente für ${call.name}: ${e.message?.take(200)}"))
        }
        if (tool == null) return finish(call, number, ToolResult.error("Unbekanntes Tool '${call.name}'."))
        host.emit(AgentEvent.ToolStarted(call, tool.describeCall(args)))
        if (tool.access !in mode.allowed || (tool.access == ToolAccess.DELEGATE && !options.allowSubagents)) {
            return finish(call, number, ToolResult.error(accessDenied(tool)), tool)
        }
        if (options.writeScope != null && tool.access == ToolAccess.WRITE && !tool.scopedWrites) {
            return finish(call, number, ToolResult.error(
                "Tool '${tool.name}' ist für dich gesperrt: seine Schreibzugriffe lassen sich nicht auf deinen Schreibbereich begrenzen. " +
                    "Führe die nötige Änderung in deinem Bericht unter „Offene Punkte“ auf.",
            ), tool)
        }
        val runClient = client
        val label = options.changeLabel
        val ctx = ToolContext(
            project = project, sandbox = sandbox, changes = changes, runId = options.changeRunId ?: runId,
            conversationId = options.changeConversationId ?: conversation.id,
            settings = settings, readCache = readCache, callNumber = number,
            confirm = if (label == null) ::confirm else ({ confirm("Sub-Agent „$label“: $it") }),
            askUser = { host.askUser(it) },
            callId = call.id,
            subagents = if (tool.access == ToolAccess.DELEGATE && runClient != null) {
                SubagentLauncher(project, conversation, model, mode, runId, host, call.id, runClient) { abortedSubagents[call.id] = it }
            } else {
                null
            },
            writeScope = options.writeScope,
            changeLabel = label,
            onWrite = options.onWrite,
        )
        val result = try {
            tool.execute(ctx, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProcessCanceledException) {
            throw CancellationException("abgebrochen").also { it.initCause(e) }
        } catch (e: AccessDeniedException) {
            ToolResult.error(e.message ?: "Zugriff verweigert.")
        } catch (e: ToolInputException) {
            ToolResult.error(e.message ?: "Ungültige Eingabe.")
        } catch (e: Exception) {
            LOG.warn("Tool ${tool.name} fehlgeschlagen", e)
            ToolResult.error("Fehler in ${tool.name}: ${e.message ?: e.javaClass.simpleName}")
        }
        return finish(call, number, result, tool)
    }

    private fun accessDenied(tool: AgentTool): String = when (tool.access) {
        ToolAccess.DELEGATE -> if (options.allowSubagents) {
            "Tool '${tool.name}' gibt es nur im Analyse- und Orchestrator-Modus (aktuell: ${mode.label}). Arbeite selbst mit den " +
                "verfügbaren Tools oder schlage dem Nutzer einen dieser Modi vor."
        } else {
            "Tool '${tool.name}' ist für Sub-Agenten nicht verfügbar. Bearbeite deine Aufgabe selbst mit den lesenden Tools."
        }
        else -> "Tool '${tool.name}' ist im Modus ${mode.label} nicht erlaubt (nur lesend). " +
            "Beschreibe die Änderung stattdessen oder schlage dem Nutzer den Code- oder Orchestrator-Modus vor."
    }

    /**
     * Regeln mit Dateimuster für die Pfade eines Tool-Aufrufs, die im gesendeten Verlauf noch fehlen. Werden an das
     * Tool-Ergebnis angehängt (append-only, Cache bleibt erhalten); [injected] wird fortgeschrieben.
     */
    private fun rulesFor(call: ToolCall, rules: List<ScopedRule>, injected: MutableSet<String>, sandbox: ProjectSandbox): String {
        val args = try {
            StreamAccumulator.json.parseToJsonElement(call.arguments.ifBlank { "{}" }).jsonObject
        } catch (_: Exception) {
            return ""
        }
        val paths = PATH_ARGS.mapNotNull { (args[it] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .mapNotNull { raw ->
                try {
                    val policy = sandbox.policy()
                    policy.relative(policy.resolveForRead(raw))
                } catch (_: Exception) {
                    raw.replace('\\', '/').removePrefix("./").trim('/').takeIf { it.isNotBlank() }
                }
            }
        if (paths.isEmpty()) return ""
        val matching = RuleInjection.matching(rules, paths, injected)
        if (matching.isEmpty()) return ""
        matching.forEach { injected += it.name.lowercase() }
        return "\n\nProject rules for this path (follow them for all work on matching files):\n" + RuleInjection.renderAll(matching)
    }

    /** Vollständig gestreamte Argumente sind ein JSON-Objekt; ein am Limit abgeschnittenes Präfix nie. */
    private fun isCompleteArguments(arguments: String): Boolean =
        arguments.isNotBlank() && runCatching { StreamAccumulator.json.parseToJsonElement(arguments) is JsonObject }.getOrDefault(false)

    private fun finish(call: ToolCall, number: Int, result: ToolResult, tool: AgentTool? = null): ToolResult {
        val limit = tool?.maxResultChars(settings) ?: (settings.maxToolResultChars + 2000)
        val text = "[#$number] " + ToolSupport.truncate(result.text, limit)
        val final = result.copy(text = text)
        host.emit(AgentEvent.ToolFinished(call, final))
        return final
    }

    private suspend fun confirm(message: String): Boolean = withContext(Dispatchers.EDT) {
        Messages.showYesNoDialog(project, message, "OO Assistant", "Erlauben", "Ablehnen", Messages.getQuestionIcon()) == Messages.YES
    }

    companion object {
        private val LOG = logger<AgentRunner>()
        private const val MCP_WAIT_MS = 15_000L
        /** Höchstens alle 50 ms ein StreamDelta-Event. */
        private const val STREAM_EMIT_INTERVAL_NANOS = 50_000_000L
        /** Argumente, die bei Tools einen Dateipfad enthalten (für Regeln mit Dateimuster). */
        private val PATH_ARGS = listOf("path", "from", "to", "source", "target", "destination", "new_path")
    }
}
