package oo.assistant.agent

import com.intellij.openapi.project.Project
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Conversation
import oo.assistant.chat.Durations
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.Role
import oo.assistant.chat.UserQuestion
import oo.assistant.llm.LiteLlmClient
import oo.assistant.sandbox.ToolInputException
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optString
import java.util.UUID

/** Eine Teilaufgabe des Analyse-Modus für einen Sub-Agenten. */
data class SubagentTask(
    val title: String,
    val kind: Kind,
    val instructions: String,
    /** Einstiegspunkte (z. B. `pfad:zeile`), mit denen der Sub-Agent beginnen soll. */
    val focus: String? = null,
) {
    enum class Kind(val id: String, val label: String) {
        /** Bereich untersuchen und Befunde melden. */
        INVESTIGATE("investigate", "Untersuchung"),
        /** Einen Befund zu widerlegen versuchen. */
        VERIFY("verify", "Gegenprüfung"),
        ;

        companion object {
            fun of(id: String?): Kind? = entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
        }
    }

    companion object {
        const val MAX_TASKS = 6
        private const val MAX_TITLE = 80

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
                    ?: throw ToolInputException("Aufgabe ${i + 1}: unbekannte Art '$kindId' (erlaubt: investigate, verify).")
                SubagentTask(
                    title = obj.optString("title")?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TITLE) ?: "Aufgabe ${i + 1}",
                    kind = kind,
                    instructions = instructions,
                    focus = obj.optString("focus")?.trim()?.takeIf { it.isNotEmpty() },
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
) {
    val failed: Boolean get() = report.isNullOrBlank()

    companion object {
        fun of(task: SubagentTask, conversation: Conversation, toolCalls: Int, durationMs: Long = 0): SubagentResult {
            val messages = synchronized(conversation) { conversation.messages.toList() }
            val lastAssistant = messages.lastOrNull { it.role == Role.ASSISTANT }
            val complete = lastAssistant != null && lastAssistant.toolCalls.isEmpty() && !lastAssistant.content.isNullOrBlank()
            // Ohne Abschluss zumindest den letzten Zwischenstand weitergeben
            val report = if (complete) lastAssistant!!.content else messages.lastOrNull { it.role == Role.ASSISTANT && !it.content.isNullOrBlank() }?.content
            val notes = messages.filter { it.role == Role.NOTICE && it.compaction == null }.mapNotNull { it.content?.takeIf(String::isNotBlank) }
            return SubagentResult(task, report?.trim(), complete, toolCalls, notes, durationMs)
        }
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
    private val HEADER = Regex("""^Reports of (\d+) subagent""")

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

/**
 * Startet die Sub-Agenten eines `run_subagents`-Aufrufs: je Aufgabe ein eigener [AgentRunner] mit frischem Verlauf,
 * nur lesend (Modus Ask), ohne Rückfragen und ohne weitere Sub-Agenten. System-Prompt, eingefrorener Kontext und
 * Tool-Definitionen sind dieselben wie beim Haupt-Agenten, damit der Prompt-Cache greift. Die Läufe laufen parallel
 * (höchstens [oo.assistant.settings.AssistantSettingsState.subagentParallelism]); ihre Token-Nutzung wird dem
 * Eltern-Chat zugerechnet. Abbruch des Eltern-Laufs bricht alle Sub-Agenten ab.
 */
class SubagentLauncher(
    private val project: Project,
    private val parent: Conversation,
    private val parentModel: String,
    private val parentHost: RunHost,
    private val callId: String,
    private val client: LiteLlmClient,
) {
    suspend fun run(tasks: List<SubagentTask>): List<SubagentResult> {
        val settings = AssistantSettings.get()
        val model = settings.subagentModel?.trim().orEmpty().ifEmpty { parentModel }
        val maxSteps = settings.subagentMaxIterations.coerceIn(MIN_STEPS, MAX_STEPS)
        val progress = SubagentProgressTracker(tasks) { summary, details ->
            parentHost.emit(AgentEvent.SubagentProgress(callId, summary, details))
        }
        progress.publish()
        val semaphore = Semaphore(settings.subagentParallelism.coerceIn(1, SubagentTask.MAX_TASKS))
        return coroutineScope {
            // Laufzeiten sekündlich aktualisieren, auch wenn gerade kein Tool-Ereignis kommt (lange Modellantworten)
            val ticker = launch {
                while (true) {
                    delay(TICK_MS)
                    progress.publish()
                }
            }
            try {
                tasks.mapIndexed { i, task ->
                    async { semaphore.withPermit { runOne(i, task, tasks.size, model, maxSteps, progress) } }
                }.awaitAll()
            } finally {
                ticker.cancel()
            }
        }
    }

    private suspend fun runOne(index: Int, task: SubagentTask, total: Int, model: String, maxSteps: Int, progress: SubagentProgressTracker): SubagentResult {
        progress.started(index)
        val conversation = Conversation(
            id = parent.id + "-sub-" + UUID.randomUUID().toString().take(8),
            title = task.title,
            model = model,
            mode = ChatMode.ASK,
            reasoningEffort = parent.reasoningEffort,
            frozenContext = parent.frozenContext,
            frozenRulesHash = parent.frozenRulesHash,
        )
        conversation.messages += ChatMessage(Role.USER, content = Prompts.subagentBrief(task, index + 1, total, maxSteps), mode = ChatMode.ASK)
        val options = RunOptions(
            maxIterations = maxSteps,
            wrapUpPrompt = Prompts.SUBAGENT_WRAP_UP,
            cacheKey = parent.id,
            allowSubagents = false,
            trackChanges = false,
            clientFactory = { client },
        )
        try {
            AgentRunner(project, conversation, ChatMode.ASK, model, ReadCache(), SubagentHost(conversation, index, progress), options).run()
        } catch (e: kotlinx.coroutines.CancellationException) {
            progress.finished(index, null)
            throw e
        } finally {
            synchronized(parent) { parent.usage = parent.usage + conversation.usage }
        }
        val result = SubagentResult.of(task, conversation, progress.toolCalls(index), progress.elapsed(index))
        progress.finished(index, result)
        return result
    }

    /** Verlauf eines Sub-Agenten: nur im Speicher; Tool-Ereignisse werden zu Fortschritt für den Eltern-Chat. */
    private class SubagentHost(
        private val conversation: Conversation,
        private val index: Int,
        private val progress: SubagentProgressTracker,
    ) : RunHost {
        override fun append(message: ChatMessage) {
            synchronized(conversation) {
                conversation.messages += message
                conversation.updatedAt = System.currentTimeMillis()
            }
        }

        override fun emit(event: AgentEvent) {
            when (event) {
                is AgentEvent.ToolStarted -> progress.toolStarted(index, (event.call.name + " " + event.description).trim())
                is AgentEvent.ToolFinished -> progress.toolFinished(index)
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
    }
}

/**
 * Fortschritt aller Sub-Agenten eines Aufrufs; [publish] meldet Kurzfassung und eine Zeile je Sub-Agent,
 * jeweils mit der bisherigen bzw. endgültigen Laufzeit.
 */
internal class SubagentProgressTracker(
    private val tasks: List<SubagentTask>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sink: (summary: String, details: String) -> Unit,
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
        states[i] = when {
            result == null -> State.CANCELLED
            result.failed -> State.FAILED
            !result.complete -> State.INCOMPLETE
            else -> State.DONE
        }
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
        val (summary, details) = synchronized(this) { render() }
        sink(summary, details)
    }

    private inline fun update(block: () -> Unit) {
        synchronized(this) { block() }
        publish()
    }

    /** Muss unter der Sperre laufen. */
    internal fun render(): Pair<String, String> {
        val now = clock()
        val finished = states.count { it != State.QUEUED && it != State.RUNNING }
        // Alle fertig: Gesamtdauer bis zum letzten Ende, nicht bis jetzt
        val end = if (finished == tasks.size) (finishedAt.maxOrNull()?.takeIf { it > 0 } ?: now) else now
        val summary = "$finished/${tasks.size} fertig · ${calls.sum()} Tool-Aufrufe · ${Durations.format(end - createdAt)}"
        val details = tasks.indices.joinToString("\n") { i ->
            buildString {
                append('[').append(states[i].label).append("] ").append(i + 1).append(". ").append(tasks[i].title)
                append(" (").append(tasks[i].kind.label).append(") – ").append(calls[i]).append(" Tool-Aufrufe")
                if (startedAt[i] > 0) append(" · ").append(Durations.format(elapsedAt(i, now)))
                lastAction[i]?.takeIf { states[i] == State.RUNNING }?.let { append(" · ").append(it) }
            }
        }
        return summary to details
    }

    private companion object {
        const val MAX_ACTION = 90
    }
}
