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
import oo.assistant.llm.ToolArguments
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
import oo.assistant.ui.ToolConfirmDialog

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
        var pending: ToolBatch? = null
        val overhead = ContextManager.overheadTokens(conversation.frozenContext, toolDefinitions)
        val maxOutput = catalog.maxOutputTokens(model)
        val window = ContextManager.Window(maxInput, maxOutput)
        var compactionFailures = 0
        var overflowRetried = false
        val maxIterations = options.maxIterations ?: settings.maxIterations
        val injected = HashSet<String>()

        /** Fertige, noch nicht gespeicherte Ergebnisse in Aufrufreihenfolge anhängen; unfertige mit [unfinished]. */
        fun appendResults(batch: ToolBatch, unfinished: (ToolBatch.Call) -> String) {
            if (fileRules.isNotEmpty()) injected += RuleInjection.injectedNames(conversation)
            while (batch.appended < batch.calls.size) {
                val item = batch.calls[batch.appended]
                val call = item.call
                val result = item.result
                val message = if (result != null) {
                    val rules = if (fileRules.isEmpty() || result.isError) "" else rulesFor(call, fileRules, injected, sandbox)
                    ChatMessage(
                        Role.TOOL, content = result.text + rules, toolCallId = call.id, toolName = call.name,
                        isError = result.isError, runId = runId, subagents = result.subagents,
                    )
                } else {
                    // Gelesenes, das nicht im Verlauf steht, darf später nicht als „siehe dort“ referenziert werden
                    readCache.forget(item.number)
                    ChatMessage(
                        Role.TOOL, content = unfinished(item), toolCallId = call.id, toolName = call.name,
                        isError = true, runId = runId, subagents = abortedSubagents.remove(call.id).orEmpty(),
                    )
                }
                batch.appended++
                host.append(message)
            }
        }

        /** Lauf endet vorzeitig: offene Tool-Aufrufe beantworten (jeder braucht ein Ergebnis im Verlauf). */
        fun closePending(reason: String) {
            appendResults(pending ?: return) { item ->
                if (item.writing) "$reason $PARTIAL_WRITE_HINT" else reason
            }
            pending = null
        }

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
                // Tool-Calls mit unvollständigem oder ungültigem JSON: nicht ausführen und durch "{}" ersetzen,
                // damit der Verlauf bei allen weiteren Requests gültiges JSON enthält
                val outputLimitHit = result.finishReason == "length"
                val baseNumber = conversation.messages.count { it.role == Role.TOOL }
                val batch = ToolBatch(result.toolCalls.mapIndexed { i, call ->
                    val arguments = ToolArguments.normalize(call.arguments)
                    ToolBatch.Call(call.copy(arguments = arguments ?: ToolArguments.EMPTY), baseNumber + i + 1, valid = arguments != null)
                })
                val toolCalls = batch.calls.map { it.call }
                batch.calls.count { !it.valid }.takeIf { it > 0 }?.let {
                    LOG.info("$it Tool-Call(s) mit ungültigen Argumenten (finish_reason ${result.finishReason}, Ausgabelimit $maxOutput)")
                }
                val assistant = ChatMessage(
                    Role.ASSISTANT, content = result.content, toolCalls = toolCalls, runId = runId, mode = mode,
                    thinkingBlocks = result.thinkingBlocks,
                    reasoning = result.reasoning.takeIf { it.isNotBlank() },
                    reasoningMs = reasoningMs,
                )
                host.append(assistant)
                pending = batch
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
                    closePending("Nicht ausgeführt: Schrittbudget erschöpft.")
                    host.append(ChatMessage(Role.NOTICE, content = "Schrittbudget erschöpft, keine Abschlussantwort erhalten.", runId = runId, isError = true))
                    break
                }

                executeToolCalls(batch, toolsByName, runId, changes, sandbox, invalidArgumentsMessage(outputLimitHit, maxOutput))
                closePending("Nicht ausgeführt.")
                host.persist()
            }
        } catch (e: CancellationException) {
            closePending("Abgebrochen durch Nutzer.")
            host.append(ChatMessage(Role.NOTICE, content = "Abgebrochen.", runId = runId))
            throw e
        } catch (e: LlmException) {
            closePending("Nicht ausgeführt.")
            host.append(ChatMessage(Role.NOTICE, content = e.message, runId = runId, isError = true))
        } catch (e: Exception) {
            LOG.warn("Agentenlauf fehlgeschlagen", e)
            closePending("Nicht ausgeführt.")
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

    /**
     * Tool-Aufrufe einer Antwort mit ihren bisherigen Ergebnissen. Bricht der Lauf mittendrin ab, bleiben fertige
     * Ergebnisse so erhalten – das Modell hielte erledigte Änderungen sonst für nicht ausgeführt.
     */
    private class ToolBatch(val calls: List<Call>) {
        class Call(
            val call: ToolCall,
            /** Laufende Nummer im Chat (`[#n]`). */
            val number: Int,
            /** Argumente sind ein vollständiges JSON-Objekt. */
            val valid: Boolean,
        ) {
            @Volatile var result: ToolResult? = null
            /** Schreibendes Tool wurde gestartet (Änderung bei Abbruch evtl. schon ausgeführt). */
            @Volatile var writing: Boolean = false
        }

        /** So viele Ergebnisse stehen bereits im Verlauf. */
        var appended = 0
    }

    private fun invalidArgumentsMessage(outputLimitHit: Boolean, maxOutput: Int): String = if (outputLimitHit) {
        "Nicht ausgeführt: Deine Antwort wurde am Ausgabelimit ($maxOutput Tokens) abgeschnitten, " +
            "die Argumente dieses Aufrufs sind unvollständig. Teile die Änderung auf mehrere kleinere Aufrufe auf " +
            "(z. B. mehrere edit_file mit kurzen Ausschnitten statt write_file mit der ganzen Datei) und " +
            "schreibe weniger Text vor den Tool-Aufrufen."
    } else {
        "Nicht ausgeführt: Die Argumente dieses Aufrufs waren kein vollständiges, gültiges JSON-Objekt. " +
            "Rufe das Tool erneut mit gültigen Argumenten auf."
    }

    /** Aufeinanderfolgende lesende Calls laufen parallel, schreibende strikt sequenziell; Ergebnisse landen in [batch]. */
    private suspend fun executeToolCalls(
        batch: ToolBatch,
        tools: Map<String, AgentTool>,
        runId: Int,
        changes: ChangeTracker,
        sandbox: ProjectSandbox,
        invalidArguments: String,
    ) {
        fun isParallel(item: ToolBatch.Call) = item.valid && tools[item.call.name]?.access == ToolAccess.READ
        val calls = batch.calls
        var i = 0
        while (i < calls.size) {
            val item = calls[i]
            if (!item.valid) {
                item.result = finish(item.call, item.number, ToolResult.error(invalidArguments))
                i++
            } else if (isParallel(item)) {
                val parallel = calls.drop(i).takeWhile(::isParallel)
                coroutineScope {
                    parallel.map { async { it.result = executeOne(it, tools[it.call.name], runId, changes, sandbox) } }.awaitAll()
                }
                i += parallel.size
            } else {
                item.result = executeOne(item, tools[item.call.name], runId, changes, sandbox)
                i++
            }
        }
    }

    private suspend fun executeOne(
        item: ToolBatch.Call,
        tool: AgentTool?,
        runId: Int,
        changes: ChangeTracker,
        sandbox: ProjectSandbox,
    ): ToolResult {
        val call = item.call
        val number = item.number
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
        val asking = label?.let { "Sub-Agent „$it“: " }.orEmpty()
        val ctx = ToolContext(
            project = project, sandbox = sandbox, changes = changes, runId = options.changeRunId ?: runId,
            conversationId = options.changeConversationId ?: conversation.id,
            settings = settings, readCache = readCache, callNumber = number,
            confirm = { confirm(asking + it) },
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
            confirmDetails = { message, details ->
                withContext(Dispatchers.EDT) { ToolConfirmDialog(project, asking + message, details).showAndGet() }
            },
        )
        item.writing = tool.access == ToolAccess.WRITE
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
        private const val PARTIAL_WRITE_HINT =
            "Die Änderung kann bereits ganz oder teilweise ausgeführt sein – vor weiteren Änderungen den aktuellen Stand prüfen."
        /** Höchstens alle 50 ms ein StreamDelta-Event. */
        private const val STREAM_EMIT_INTERVAL_NANOS = 50_000_000L
        /** Argumente, die bei Tools einen Dateipfad enthalten (für Regeln mit Dateimuster). */
        private val PATH_ARGS = listOf("path", "from", "to", "source", "target", "destination", "new_path")
    }
}
