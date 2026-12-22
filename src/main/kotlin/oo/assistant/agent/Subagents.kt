package oo.assistant.agent

import com.intellij.openapi.project.Project
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import oo.assistant.changes.ChangeTracker
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.Durations
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.Role
import oo.assistant.chat.SubagentTranscript
import oo.assistant.chat.UserQuestion
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.ModelNames
import oo.assistant.llm.ReasoningEffort
import oo.assistant.llm.ReasoningSupport
import oo.assistant.sandbox.ToolInputException
import oo.assistant.sandbox.WriteScope
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optString
import java.util.UUID

/** Eine Teilaufgabe für einen Sub-Agenten (Analyse- und Orchestrator-Modus). */
data class SubagentTask(
    val title: String,
    val kind: Kind,
    val instructions: String,
    /** Einstiegspunkte (z. B. `pfad:zeile`), mit denen der Sub-Agent beginnen soll. */
    val focus: String? = null,
    /** Nur [Kind.IMPLEMENT]: Schreibbereich (Pfade bzw. Globs relativ zum Projekt-Root, siehe [WriteScope]). */
    val writeScope: List<String> = emptyList(),
    /** Modell wie vom Agenten angegeben (aufgelöst beim Start); `null` = Vorgabe aus den Einstellungen. */
    val model: String? = null,
    /** Reasoning-Aufwand; `null` = wie der Eltern-Chat. */
    val reasoning: ReasoningEffort? = null,
) {
    enum class Kind(val id: String, val label: String) {
        /** Bereich untersuchen und Befunde melden. */
        INVESTIGATE("investigate", "Untersuchung"),
        /** Einen Befund zu widerlegen versuchen. */
        VERIFY("verify", "Gegenprüfung"),
        /** Änderungen umsetzen, nur innerhalb des Schreibbereichs (Orchestrator-Modus). */
        IMPLEMENT("implement", "Umsetzung"),
        ;

        companion object {
            fun of(id: String?): Kind? = entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
        }
    }

    companion object {
        const val MAX_TASKS = 6
        private const val MAX_TITLE = 80
        /** Erlaubte Werte für `reasoning_effort` (Schema und Fehlermeldungen). */
        val REASONING_IDS: List<String> = listOf("default") + ReasoningEffort.entries.mapNotNull { it.apiValue }
        private val REASONING_VALUES = REASONING_IDS.joinToString(", ")

        /** Aufgaben aus den Tool-Argumenten (`tasks`); wirft [ToolInputException] bei ungültiger Eingabe. */
        fun parseAll(args: JsonObject): List<SubagentTask> {
            val array = args["tasks"] as? JsonArray ?: throw ToolInputException("Parameter 'tasks' fehlt.")
            if (array.isEmpty()) throw ToolInputException("'tasks' ist leer – mindestens eine Aufgabe angeben.")
            if (array.size > MAX_TASKS) {
                throw ToolInputException("Höchstens $MAX_TASKS Aufgaben pro Aufruf – fasse Bereiche zusammen oder starte eine weitere Runde.")
            }
            return array.mapIndexed { i, element ->
                val obj = element as? JsonObject ?: throw ToolInputException("Aufgabe ${i + 1} ist kein Objekt.")
                val instructions = obj.optString("instructions")?.trim().orEmpty()
                if (instructions.isEmpty()) throw ToolInputException("Aufgabe ${i + 1}: 'instructions' fehlt.")
                val kindId = obj.optString("kind")
                val kind = if (kindId.isNullOrBlank()) Kind.INVESTIGATE else Kind.of(kindId)
                    ?: throw ToolInputException("Aufgabe ${i + 1}: unbekannte Art '$kindId' (erlaubt: investigate, verify, implement).")
                val scope = when (val raw = obj["write_scope"]) {
                    is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    is JsonPrimitive -> listOfNotNull(raw.contentOrNull?.trim()?.takeIf(String::isNotEmpty))
                    else -> emptyList()
                }
                if (kind == Kind.IMPLEMENT) WriteScope.validate(scope)?.let { throw ToolInputException("Aufgabe ${i + 1}: $it") }
                val reasoningId = obj.optString("reasoning_effort")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val reasoning = when (reasoningId) {
                    null -> null
                    "default" -> ReasoningEffort.DEFAULT
                    else -> ReasoningEffort.fromApiValue(reasoningId) ?: throw ToolInputException(
                        "Aufgabe ${i + 1}: unbekannter reasoning_effort '$reasoningId' (erlaubt: $REASONING_VALUES).",
                    )
                }
                SubagentTask(
                    title = obj.optString("title")?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TITLE) ?: "Aufgabe ${i + 1}",
                    kind = kind,
                    instructions = instructions,
                    focus = obj.optString("focus")?.trim()?.takeIf { it.isNotEmpty() },
                    writeScope = if (kind == Kind.IMPLEMENT) scope else emptyList(),
                    model = obj.optString("model")?.trim()?.takeIf { it.isNotEmpty() },
                    reasoning = reasoning,
                )
            }
        }
    }
}

/** Ergebnis eines Sub-Agenten. [complete] = Lauf endete mit einer Antwort ohne weitere Tool-Aufrufe. */
data class SubagentResult(
    val task: SubagentTask,
    val report: String?,
    val complete: Boolean,
    val toolCalls: Int,
    /** Hinweise aus dem Lauf (Fehler, abgeschnittene Antwort). */
    val notes: List<String> = emptyList(),
    /** Laufzeit des Sub-Agenten (ohne Wartezeit auf einen freien Platz); 0 = unbekannt. */
    val durationMs: Long = 0,
    /** Verlauf für die Anzeige ([SubagentTranscripts.display]). */
    val messages: List<ChatMessage> = emptyList(),
    /** Nur Umsetzung: geänderte Dateien, z. B. „src/Cart.php (+3 −1)“. */
    val changedFiles: List<String> = emptyList(),
    /** Modell und Reasoning für die Anzeige, z. B. „claude-sonnet-5-5 · Hoch“. */
    val detail: String? = null,
) {
    val failed: Boolean get() = report.isNullOrBlank()

    internal val state: SubagentProgressTracker.State
        get() = when {
            failed -> SubagentProgressTracker.State.FAILED
            !complete -> SubagentProgressTracker.State.INCOMPLETE
            else -> SubagentProgressTracker.State.DONE
        }

    fun transcript(): SubagentTranscript =
        SubagentTranscript(task.title, task.kind.label, state.label, toolCalls, durationMs, messages, changedFiles, detail)

    companion object {
        fun of(
            task: SubagentTask,
            conversation: Conversation,
            toolCalls: Int,
            durationMs: Long = 0,
            changedFiles: List<String> = emptyList(),
            detail: String? = null,
        ): SubagentResult {
            val messages = synchronized(conversation) { conversation.messages.toList() }
            val lastAssistant = messages.lastOrNull { it.role == Role.ASSISTANT }
            val complete = lastAssistant != null && lastAssistant.toolCalls.isEmpty() && !lastAssistant.content.isNullOrBlank()
            // Ohne Abschluss zumindest den letzten Zwischenstand weitergeben
            val report = if (complete) lastAssistant!!.content else messages.lastOrNull { it.role == Role.ASSISTANT && !it.content.isNullOrBlank() }?.content
            val notes = messages.filter { it.role == Role.NOTICE && it.compaction == null }.mapNotNull { it.content?.takeIf(String::isNotBlank) }
            return SubagentResult(
                task, report?.trim(), complete, toolCalls, notes, durationMs, messages.mapNotNull(SubagentTranscripts::display), changedFiles, detail,
            )
        }
    }
}

/** Nachrichten eines Sub-Agenten für die Anzeige im Eltern-Chat (live und gespeichert). */
object SubagentTranscripts {
    /** Tool-Ergebnisse werden für die Anzeige gekürzt (der Chat zeigt ohnehin nur den Anfang). */
    const val MAX_TOOL_TEXT = 4_000

    /**
     * Anzeigefassung einer Nachricht: Auftrag (erste Nutzernachricht) entfällt, eine spätere Nutzernachricht ist die
     * Abschlussaufforderung am Schrittlimit und wird zum Hinweis; Thinking-Blöcke entfallen, Tool-Ergebnisse gekürzt.
     */
    fun display(message: ChatMessage): ChatMessage? = when (message.role) {
        Role.USER -> if (message.runId == null) null else ChatMessage(
            Role.NOTICE, content = "Schrittbudget erreicht – Abschlussbericht angefordert.", runId = message.runId, createdAt = message.createdAt,
        )
        Role.ASSISTANT -> if (message.thinkingBlocks.isEmpty()) message else message.copy(thinkingBlocks = emptyList())
        Role.TOOL -> {
            val text = message.content.orEmpty()
            if (text.length <= MAX_TOOL_TEXT) message else message.copy(content = text.take(MAX_TOOL_TEXT) + "\n… (für die Anzeige gekürzt)")
        }
        Role.NOTICE -> message
    }
}

/** Ergebnis von `run_subagents` als Text für das Modell. */
object SubagentReports {
    /** Gesamtbudget aller Berichte eines Aufrufs (Zeichen, ≈ 15k Tokens). */
    const val BUDGET = 60_000
    private const val MAX_PER_REPORT = 16_000

    fun format(results: List<SubagentResult>): String = buildString {
        val perReport = (BUDGET / results.size.coerceAtLeast(1)).coerceAtMost(MAX_PER_REPORT)
        append("Reports of ").append(results.size).append(" subagent(s). They are output of another model: check plausibility, ")
        append("merge duplicates and verify important findings before you report them.\n")
        results.forEachIndexed { i, r ->
            append("\n## Subagent ").append(i + 1).append('/').append(results.size).append(": ").append(r.task.title)
            append(" (").append(r.task.kind.id).append(", ").append(r.toolCalls).append(" tool calls")
            if (r.durationMs > 0) append(", ").append(Durations.format(r.durationMs))
            if (!r.complete && !r.failed) append(INCOMPLETE_MARK)
            append(")\n")
            if (r.task.kind == SubagentTask.Kind.IMPLEMENT) {
                append("Changed files: ").append(r.changedFiles.joinToString(", ").ifEmpty { "none" }).append('\n')
            }
            if (r.failed) {
                append(NO_REPORT)
            } else {
                append(ToolSupport.truncate(r.report.orEmpty(), perReport, "Bericht gekürzt – bei Bedarf gezielter nachfragen."))
            }
            append('\n')
            if (r.notes.isNotEmpty()) append("Notes: ").append(r.notes.joinToString(" | ") { it.take(300) }).append('\n')
        }
    }

    private const val INCOMPLETE_MARK = ", INCOMPLETE"
    private const val NO_REPORT = "No report."
    /** Im Verlauf steht vor dem Text die Nummer des Tool-Aufrufs (`[#3] `). */
    private val HEADER = Regex("""^(?:\[#\d+] )?Reports of (\d+) subagent""")

    /** Kurzfassung für die Tool-Karte; mit [durationMs] (> 0) samt Gesamtdauer des Aufrufs. */
    fun summary(results: List<SubagentResult>, durationMs: Long = 0): String =
        summary(results.count { it.complete }, results.size, durationMs)

    /**
     * Kurzfassung aus einem gespeicherten Ergebnistext ([format]) – für Chats aus dem Verlauf, in denen nur der Text
     * und die Zeitstempel erhalten sind. `null`, wenn der Text kein Bericht ist (z. B. Fehlermeldung).
     */
    fun summaryOf(text: String, durationMs: Long): String? {
        val total = HEADER.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val incomplete = Regex(Regex.escape("$INCOMPLETE_MARK)\n")).findAll(text).count() +
            Regex(Regex.escape(")\n$NO_REPORT")).findAll(text).count()
        return summary((total - incomplete).coerceAtLeast(0), total, durationMs)
    }

    private fun summary(ok: Int, total: Int, durationMs: Long): String {
        val base = if (ok == total) "$total Berichte" else "$ok/$total vollständig"
        return if (durationMs > 0) base + " · " + Durations.format(durationMs) else base
    }
}

/** Aufgelöste Ausführung einer Aufgabe: Modell, Reasoning, Schrittbudget, Schreibbereich. */
internal data class SubagentPlan(
    val model: String,
    val reasoning: ReasoningEffort,
    val maxSteps: Int,
    val scope: WriteScope?,
) {
    /** Anzeige, z. B. „claude-sonnet-5-5 · Hoch“. */
    val detail: String get() = model + if (reasoning != ReasoningEffort.DEFAULT) " · " + reasoning.label else ""
}

/**
 * Startet die Sub-Agenten eines `run_subagents`-Aufrufs: je Aufgabe ein eigener [AgentRunner] mit frischem Verlauf,
 * ohne Rückfragen und ohne weitere Sub-Agenten. Untersuchen und Prüfen laufen nur lesend (Modus Ask), Umsetzen
 * (nur aus dem Orchestrator-Modus) im Modus Code mit hart erzwungenem Schreibbereich; ihre Änderungen laufen unter
 * Laufnummer und Chat des Orchestrators (ein Undo-Schritt, ein Review). System-Prompt, eingefrorener Kontext und
 * Tool-Definitionen sind dieselben wie beim Haupt-Agenten, damit der Prompt-Cache greift. Die Läufe laufen parallel
 * (höchstens [oo.assistant.settings.AssistantSettingsState.subagentParallelism]); Umsetzungen mit überschneidendem
 * Schreibbereich nacheinander in der angegebenen Reihenfolge. Token-Nutzung zählt zum Eltern-Chat; Abbruch des
 * Eltern-Laufs bricht alle Sub-Agenten ab.
 */
class SubagentLauncher(
    private val project: Project,
    private val parent: Conversation,
    private val parentModel: String,
    private val parentMode: ChatMode,
    /** Laufnummer des Orchestrators: unter ihr werden die Änderungen der Sub-Agenten verbucht. */
    private val parentRunId: Int,
    private val parentHost: RunHost,
    private val callId: String,
    private val client: LiteLlmClient,
    /**
     * Bei Abbruch: Verläufe bis dahin (fertige Sub-Agenten mit Ergebnis, laufende als abgebrochen), damit sie mit der
     * Abbruch-Antwort des Aufrufs gespeichert werden.
     */
    private val onAbort: (List<SubagentTranscript>) -> Unit = {},
) {
    /** Verlauf je Sub-Agent (gesetzt beim Start) bzw. Ergebnis (gesetzt am Ende) – für [onAbort]. */
    private val conversations = HashMap<Int, Conversation>()
    private val results = HashMap<Int, SubagentResult>()
    /** Je umsetzendem Sub-Agent: geänderte Dateien mit Inhalt vor seiner ersten Änderung (`null` = neu). */
    private val writes = HashMap<Int, LinkedHashMap<String, String?>>()

    suspend fun run(tasks: List<SubagentTask>): List<SubagentResult> {
        val settings = AssistantSettings.get()
        val plans = plan(tasks)
        val progress = SubagentProgressTracker(tasks, details = plans.map { it.detail }) { summary, agents ->
            parentHost.emit(AgentEvent.SubagentProgress(callId, summary, agents))
        }
        progress.publish()
        val semaphore = Semaphore(settings.subagentParallelism.coerceIn(1, SubagentTask.MAX_TASKS))
        try {
            return runAll(tasks, plans, progress, semaphore)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // coroutineScope kehrt erst zurück, wenn alle Sub-Agenten beendet sind: ihre Verläufe sind vollständig
            onAbort(withContext(NonCancellable) { abortedTranscripts(tasks, plans, progress) })
            throw e
        }
    }

    /** Modelle, Reasoning, Budget und Schreibbereich je Aufgabe – Fehler (unbekanntes Modell …) vor dem ersten Start. */
    internal fun plan(tasks: List<SubagentTask>): List<SubagentPlan> {
        if (parentMode != ChatMode.ORCHESTRATE && tasks.any { it.kind == SubagentTask.Kind.IMPLEMENT }) {
            throw ToolInputException(
                "Aufgaben der Art 'implement' gibt es nur im Orchestrator-Modus (aktuell: ${parentMode.label}). " +
                    "Nutze investigate oder verify.",
            )
        }
        val settings = AssistantSettings.get()
        val catalog = ModelCatalog.get()
        return tasks.mapIndexed { i, task ->
            val implement = task.kind == SubagentTask.Kind.IMPLEMENT
            val default = (if (implement) settings.implementModel else settings.subagentModel)?.trim().orEmpty().ifEmpty { parentModel }
            val model = task.model?.let { wanted ->
                when (val r = ModelNames.resolve(wanted, catalog.models)) {
                    is ModelNames.Resolution.Found -> r.id
                    is ModelNames.Resolution.Failed -> throw ToolInputException("Aufgabe ${i + 1}: ${r.message}")
                }
            } ?: default
            val wantedReasoning = task.reasoning
            if (wantedReasoning != null && wantedReasoning != ReasoningEffort.DEFAULT && catalog.models.isNotEmpty()) {
                val levels = ReasoningSupport.levels(model, catalog.info(model))
                if (wantedReasoning !in levels) {
                    val possible = levels.mapNotNull { it.apiValue }.joinToString(", ").ifEmpty { "keine – Feld weglassen" }
                    throw ToolInputException(
                        "Aufgabe ${i + 1}: Modell '$model' unterstützt reasoning_effort '${wantedReasoning.apiValue}' nicht (möglich: $possible).",
                    )
                }
            }
            val steps = if (implement) settings.implementMaxIterations else settings.subagentMaxIterations
            SubagentPlan(
                model, wantedReasoning ?: parent.reasoningEffort, steps.coerceIn(MIN_STEPS, MAX_STEPS),
                if (implement) WriteScope(task.writeScope) else null,
            )
        }
    }

    private suspend fun abortedTranscripts(
        tasks: List<SubagentTask>,
        plans: List<SubagentPlan>,
        progress: SubagentProgressTracker,
    ): List<SubagentTranscript> = tasks.mapIndexed { i, task ->
        synchronized(this) { results[i] }?.transcript() ?: SubagentTranscript(
            task.title, task.kind.label, SubagentProgressTracker.State.CANCELLED.label,
            progress.toolCalls(i), progress.elapsed(i),
            synchronized(this) { conversations[i] }?.let { c -> synchronized(c) { c.messages.toList() } }.orEmpty()
                .mapNotNull(SubagentTranscripts::display),
            changedFiles(i), plans[i].detail,
        )
    }

    private suspend fun runAll(
        tasks: List<SubagentTask>,
        plans: List<SubagentPlan>,
        progress: SubagentProgressTracker,
        semaphore: Semaphore,
    ): List<SubagentResult> {
        return coroutineScope {
            // Laufzeiten sekündlich aktualisieren, auch wenn gerade kein Tool-Ereignis kommt (lange Modellantworten)
            val ticker = launch {
                while (true) {
                    delay(TICK_MS)
                    progress.publish()
                }
            }
            try {
                val jobs = ArrayList<Deferred<SubagentResult>>(tasks.size)
                tasks.forEachIndexed { i, task ->
                    // Überschneidende Schreibbereiche: erst nach den früheren Aufgaben (ohne dabei einen Platz zu belegen)
                    val before = dependencies(plans, i).map { jobs[it] }
                    jobs += async {
                        before.forEach { it.join() }
                        semaphore.withPermit { runOne(i, task, tasks.size, plans[i], progress) }
                    }
                }
                jobs.awaitAll()
            } finally {
                ticker.cancel()
            }
        }
    }

    private suspend fun runOne(index: Int, task: SubagentTask, total: Int, plan: SubagentPlan, progress: SubagentProgressTracker): SubagentResult {
        progress.started(index)
        val implement = task.kind == SubagentTask.Kind.IMPLEMENT
        val mode = if (implement) ChatMode.CODE else ChatMode.ASK
        val conversation = Conversation(
            id = parent.id + "-sub-" + UUID.randomUUID().toString().take(8),
            title = task.title,
            model = plan.model,
            mode = mode,
            reasoningEffort = plan.reasoning,
            frozenContext = parent.frozenContext,
            frozenRulesHash = parent.frozenRulesHash,
        )
        conversation.messages += ChatMessage(Role.USER, content = Prompts.subagentBrief(task, index + 1, total, plan.maxSteps), mode = mode)
        val written = LinkedHashMap<String, String?>()
        synchronized(this) {
            conversations[index] = conversation
            if (implement) writes[index] = written
        }
        val options = RunOptions(
            maxIterations = plan.maxSteps,
            wrapUpPrompt = Prompts.subagentWrapUp(task.kind),
            cacheKey = parent.id,
            allowSubagents = false,
            trackChanges = false,
            clientFactory = { client },
            writeScope = plan.scope,
            changeRunId = parentRunId,
            changeConversationId = parent.id,
            changeLabel = if (implement) task.title else null,
            onWrite = { rel, before -> synchronized(written) { if (rel !in written) written[rel] = before } },
        )
        try {
            val host = SubagentHost(conversation, index, progress) { parentHost.emit(AgentEvent.Subagent(callId, index, it)) }
            AgentRunner(project, conversation, mode, plan.model, ReadCache(), host, options).run()
        } catch (e: kotlinx.coroutines.CancellationException) {
            progress.finished(index, null)
            throw e
        } finally {
            synchronized(parent) { parent.usage = parent.usage + conversation.usage }
        }
        val result = SubagentResult.of(task, conversation, progress.toolCalls(index), progress.elapsed(index), changedFiles(index), plan.detail)
        synchronized(this) { results[index] = result }
        progress.finished(index, result)
        return result
    }

    /** Geänderte Dateien eines umsetzenden Sub-Agenten: Stand vor seiner ersten Änderung gegen jetzt. */
    private suspend fun changedFiles(index: Int): List<String> {
        val written = synchronized(this) { writes[index] } ?: return emptyList()
        val before = synchronized(written) { written.toMap() }
        val tracker = ChangeTracker.get(project)
        return before.mapNotNull { (rel, old) ->
            val now = tracker.currentContent(rel)
            when {
                old == now -> null
                old == null -> "$rel (neu)"
                now == null -> "$rel (gelöscht)"
                else -> tracker.countLines(old, now).let { (added, removed) -> "$rel (+$added −$removed)" }
            }
        }
    }

    /**
     * Verlauf eines Sub-Agenten: nur im Speicher (gespeichert wird er mit dem Ergebnis des Aufrufs). Nachrichten und
     * Stream gehen über [forward] an den Eltern-Chat, Tool-Ereignisse zusätzlich in den Fortschritt.
     */
    private class SubagentHost(
        private val conversation: Conversation,
        private val index: Int,
        private val progress: SubagentProgressTracker,
        private val forward: (AgentEvent) -> Unit,
    ) : RunHost {
        override fun append(message: ChatMessage) {
            val i = synchronized(conversation) {
                conversation.messages += message
                conversation.updatedAt = System.currentTimeMillis()
                conversation.messages.lastIndex
            }
            SubagentTranscripts.display(message)?.let { forward(AgentEvent.MessageAdded(it, i)) }
        }

        override fun emit(event: AgentEvent) {
            when (event) {
                is AgentEvent.ToolStarted -> progress.toolStarted(index, (event.call.name + " " + event.description).trim())
                is AgentEvent.ToolFinished -> {
                    progress.toolFinished(index)
                    forward(event)
                }
                is AgentEvent.StreamStarted, is AgentEvent.StreamDelta -> forward(event)
                else -> {}
            }
        }

        override fun persist() {}

        override suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = QuestionResponse.Unavailable
    }

    companion object {
        const val MIN_STEPS = 5
        const val MAX_STEPS = 200
        private const val TICK_MS = 1000L

        /** Frühere Aufgaben, deren Schreibbereich sich mit dem von [index] überschneidet (laufen vorher). */
        internal fun dependencies(plans: List<SubagentPlan>, index: Int): List<Int> {
            val scope = plans[index].scope ?: return emptyList()
            return (0 until index).filter { j -> plans[j].scope?.overlaps(scope) == true }
        }
    }
}

/** Stand eines Sub-Agenten für die Anzeige. [action] = laufender Tool-Aufruf (nur solange [running]). */
data class SubagentStatus(
    val state: String,
    val running: Boolean,
    val toolCalls: Int,
    /** Bisherige bzw. endgültige Laufzeit; 0 = noch nicht gestartet. */
    val elapsedMs: Long,
    val action: String? = null,
    /** Modell und Reasoning, z. B. „claude-sonnet-5-5 · Hoch“. */
    val detail: String? = null,
) {
    /** Kurzfassung, z. B. „läuft · 3 Tool-Aufrufe · 12 s“. */
    val text: String
        get() = buildString {
            append(state).append(" · ").append(toolCalls).append(if (toolCalls == 1) " Tool-Aufruf" else " Tool-Aufrufe")
            if (elapsedMs > 0) append(" · ").append(Durations.format(elapsedMs))
        }

    companion object {
        fun of(transcript: SubagentTranscript) = SubagentStatus(
            transcript.state, running = false, toolCalls = transcript.toolCalls, elapsedMs = transcript.durationMs, detail = transcript.detail,
        )
    }
}

/**
 * Fortschritt aller Sub-Agenten eines Aufrufs; [publish] meldet Kurzfassung und den Stand je Sub-Agent,
 * jeweils mit der bisherigen bzw. endgültigen Laufzeit.
 */
internal class SubagentProgressTracker(
    private val tasks: List<SubagentTask>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Modell und Reasoning je Sub-Agent (Anzeige). */
    private val details: List<String?> = emptyList(),
    private val sink: (summary: String, agents: List<SubagentStatus>) -> Unit,
) {
    enum class State(val label: String) {
        QUEUED("wartet"), RUNNING("läuft"), DONE("fertig"), INCOMPLETE("unvollständig"), FAILED("ohne Bericht"), CANCELLED("abgebrochen"),
    }

    private val states = Array(tasks.size) { State.QUEUED }
    private val calls = IntArray(tasks.size)
    private val lastAction = arrayOfNulls<String>(tasks.size)
    /** Beginn des Aufrufs bzw. je Sub-Agent Start und Ende (0 = noch nicht). */
    private val createdAt = clock()
    private val startedAt = LongArray(tasks.size)
    private val finishedAt = LongArray(tasks.size)

    fun started(i: Int) = update {
        states[i] = State.RUNNING
        startedAt[i] = clock()
    }

    fun toolStarted(i: Int, action: String) = update { lastAction[i] = action.take(MAX_ACTION) }

    fun toolFinished(i: Int) = update { calls[i]++ }

    /** `null` = abgebrochen. */
    fun finished(i: Int, result: SubagentResult?) = update {
        states[i] = result?.state ?: State.CANCELLED
        lastAction[i] = null
        if (startedAt[i] > 0) finishedAt[i] = clock()
    }

    @Synchronized
    fun toolCalls(i: Int): Int = calls[i]

    /** Bisherige bzw. endgültige Laufzeit des Sub-Agenten [i] (0 = noch nicht gestartet). */
    @Synchronized
    fun elapsed(i: Int): Long = elapsedAt(i, clock())

    private fun elapsedAt(i: Int, now: Long): Long = when {
        startedAt[i] == 0L -> 0
        finishedAt[i] > 0 -> finishedAt[i] - startedAt[i]
        else -> now - startedAt[i]
    }

    fun publish() {
        val (summary, agents) = synchronized(this) { render() }
        sink(summary, agents)
    }

    private inline fun update(block: () -> Unit) {
        synchronized(this) { block() }
        publish()
    }

    /** Muss unter der Sperre laufen. */
    internal fun render(): Pair<String, List<SubagentStatus>> {
        val now = clock()
        val finished = states.count { it != State.QUEUED && it != State.RUNNING }
        // Alle fertig: Gesamtdauer bis zum letzten Ende, nicht bis jetzt
        val end = if (finished == tasks.size) (finishedAt.maxOrNull()?.takeIf { it > 0 } ?: now) else now
        val summary = "$finished/${tasks.size} fertig · ${calls.sum()} Tool-Aufrufe · ${Durations.format(end - createdAt)}"
        val agents = tasks.indices.map { i ->
            val running = states[i] == State.RUNNING
            SubagentStatus(states[i].label, running, calls[i], elapsedAt(i, now), lastAction[i]?.takeIf { running }, details.getOrNull(i))
        }
        return summary to agents
    }

    private companion object {
        const val MAX_ACTION = 90
    }
}
