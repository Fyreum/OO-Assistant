package oo.assistant.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.AgentRunner
import oo.assistant.agent.ContextManager
import oo.assistant.agent.ProjectContextBuilder
import oo.assistant.agent.Prompts
import oo.assistant.agent.RulesLoader
import oo.assistant.agent.RunHost
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.ReasoningEffort
import oo.assistant.llm.Usage
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verwaltet Chats eines Projekts, startet Agentenläufe und verteilt Ereignisse an die UI.
 */
@Service(Service.Level.PROJECT)
class ChatService(private val project: Project, private val scope: CoroutineScope) : RunHost {

    private val store = HistoryStore(project)
    private val listeners = CopyOnWriteArrayList<(AgentEvent) -> Unit>()
    private val readCaches = ConcurrentHashMap<String, ReadCache>()

    @Volatile
    var current: Conversation = Conversation(model = AssistantSettings.get().chatModel.orEmpty())
        private set

    @Volatile
    private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    init {
        scope.launch(Dispatchers.IO) { store.cleanup(AssistantSettings.get().historyRetentionDays) }
    }

    // ------------------------------------------------------------ Chats verwalten

    fun history(): List<ConversationSummary> = store.list()

    fun newChat() {
        if (isRunning) return
        current = Conversation(
            model = current.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() },
            mode = current.mode,
            reasoningEffort = current.reasoningEffort,
        )
        emit(AgentEvent.ConversationChanged(current.id))
    }

    fun open(id: String) {
        if (isRunning) return
        val loaded = store.load(id) ?: return
        current = loaded
        emit(AgentEvent.ConversationChanged(current.id))
    }

    fun delete(id: String) {
        // Den laufenden Chat nicht unter dem Agenten wegziehen
        if (isRunning && current.id == id) return
        store.delete(id)
        readCaches.remove(id)
        if (current.id == id) newChat()
    }

    fun rename(id: String, title: String) {
        val conv = if (current.id == id) current else store.load(id) ?: return
        conv.title = title
        conv.titleGenerated = true
        synchronized(conv) { store.save(conv) }
        if (conv === current) emit(AgentEvent.ConversationChanged(conv.id))
    }

    /**
     * Erstellt eine Kopie des aktuellen Chats bis einschließlich der Antwort auf die Nutzernachricht [index]
     * und wechselt in die Kopie. Der ursprüngliche Chat bleibt unverändert.
     */
    fun fork(index: Int): Boolean {
        if (isRunning) return false
        val source = current
        val fork = synchronized(source) {
            val messages = source.messages
            if (index !in messages.indices || messages[index].role != Role.USER) return false
            val end = HistoryCuts.turnEnd(messages, index)
            val copied = messages.subList(0, end).toMutableList()
            val measured = source.lastPromptMessageCount in 1..end
            val now = System.currentTimeMillis()
            source.copy(
                id = UUID.randomUUID().toString(),
                title = source.title.removeSuffix(FORK_SUFFIX) + FORK_SUFFIX,
                createdAt = now,
                updatedAt = now,
                messages = copied,
                compaction = HistoryCuts.lastCompaction(copied),
                usage = Usage(),
                lastPromptTokens = if (measured) source.lastPromptTokens else 0,
                lastPromptMessageCount = if (measured) source.lastPromptMessageCount else 0,
            )
        }
        current = fork
        persist()
        emit(AgentEvent.ConversationChanged(fork.id))
        return true
    }

    /**
     * Löscht die Nutzernachricht [index] und alles darunter (inkl. der unmittelbar davor stehenden Hinweise
     * desselben Sendevorgangs). Eine Komprimierung, die erst danach entstand, wird mit verworfen.
     */
    private fun truncateFrom(conv: Conversation, index: Int): Boolean {
        synchronized(conv) {
            val messages = conv.messages
            if (index !in messages.indices || messages[index].role != Role.USER) return false
            val from = HistoryCuts.turnStart(messages, index)
            messages.subList(from, messages.size).clear()
            conv.compaction = HistoryCuts.lastCompaction(messages)
            if (conv.lastPromptMessageCount > from) {
                conv.lastPromptTokens = 0
                conv.lastPromptMessageCount = 0
            }
            conv.updatedAt = System.currentTimeMillis()
        }
        // Gelöschte Tool-Ergebnisse dürfen nicht mehr als „bereits gelesen“ referenziert werden
        readCaches[conv.id]?.clear()
        emit(AgentEvent.ConversationChanged(conv.id))
        return true
    }

    fun setModel(model: String) {
        current.model = model
    }

    fun setReasoningEffort(effort: ReasoningEffort) {
        current.reasoningEffort = effort
    }

    /** Setzt den Modus des aktuellen Chats; nur bei echter Änderung folgt [AgentEvent.ModeChanged]. */
    fun setMode(mode: ChatMode) {
        if (current.mode == mode) return
        current.mode = mode
        emit(AgentEvent.ModeChanged(mode))
    }

    // ------------------------------------------------------------ Anhänge im Eingabefeld

    private val pending = CopyOnWriteArrayList<AttachmentRef>()

    val pendingAttachments: List<AttachmentRef> get() = pending.toList()

    fun addAttachment(ref: AttachmentRef) {
        pending.removeIf { it.path == ref.path && it.startLine == ref.startLine && it.endLine == ref.endLine }
        pending += ref
        emit(AgentEvent.AttachmentsChanged)
    }

    fun removeAttachment(ref: AttachmentRef) {
        pending.remove(ref)
        emit(AgentEvent.AttachmentsChanged)
    }

    fun setAttachments(refs: List<AttachmentRef>) {
        pending.clear()
        pending.addAll(refs)
        emit(AgentEvent.AttachmentsChanged)
    }

    fun clearAttachments() {
        pending.clear()
        emit(AgentEvent.AttachmentsChanged)
    }

    // ------------------------------------------------------------ Senden

    /**
     * Sendet eine Nutzernachricht. Mit [replaceFrom] wird die bearbeitete Nutzernachricht an diesem Index
     * samt allen folgenden Nachrichten vorher gelöscht. Liefert `false`, wenn nichts gesendet wurde.
     */
    fun send(text: String, attachments: List<AttachmentRef>, editor: EditorContext?, replaceFrom: Int? = null): Boolean {
        if (isRunning || (text.isBlank() && attachments.isEmpty())) return false
        val conv = current
        val mode = conv.mode
        val model = conv.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() }
        if (model.isBlank()) {
            append(ChatMessage(Role.NOTICE, content = "Kein Modell gewählt. Bitte ein Modell auswählen oder in den Einstellungen festlegen.", isError = true))
            return false
        }
        if (replaceFrom != null && !truncateFrom(conv, replaceFrom)) return false
        conv.model = model
        job = scope.launch {
            emit(AgentEvent.RunStateChanged(true))
            try {
                if (conv.frozenContext == null) freezeContext(conv)
                val previous = synchronized(conv) { conv.messages.flatMap { it.attachments } }
                val composed = ContextComposer.compose(project, mode, text, attachments, editor, previous)
                composed.warnings.forEach { append(ChatMessage(Role.NOTICE, content = it, isError = true)) }
                append(ChatMessage(Role.USER, content = composed.content, display = text, attachments = composed.attachments, mode = mode))
                persist()
                AgentRunner(project, conv, mode, model, readCaches.getOrPut(conv.id) { ReadCache() }, this@ChatService).run()
                if (!conv.titleGenerated) generateTitle(conv)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Senden fehlgeschlagen", e)
                append(ChatMessage(Role.NOTICE, content = "Fehler: ${e.message}", isError = true))
            } finally {
                persist()
                emit(AgentEvent.RunStateChanged(false))
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
    }

    /**
     * Manuelle Komprimierung (Button bzw. `/compact [Fokus]`): fasst den bisherigen Verlauf mit dem kleinen
     * Modell zusammen; die nächste Nachricht startet mit Zusammenfassung statt vollem Verlauf.
     */
    fun compact(instructions: String?) {
        if (isRunning) return
        val conv = current
        if (conv.messages.none { it.role == Role.USER }) {
            append(ChatMessage(Role.NOTICE, content = "Nichts zu komprimieren – der Chat ist noch leer."))
            return
        }
        val model = conv.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() }
        if (model.isBlank()) {
            append(ChatMessage(Role.NOTICE, content = "Kein Modell gewählt.", isError = true))
            return
        }
        job = scope.launch {
            emit(AgentEvent.RunStateChanged(true))
            try {
                val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
                val overhead = ContextManager.overheadTokens(conv.frozenContext, ToolRegistry.definitions(ToolRegistry.tools(project)))
                val done = ContextManager.runCompaction(conv, this@ChatService, client, model, overhead, manual = true, instructions = instructions)
                if (done != null) readCaches[conv.id]?.clear()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Komprimierung fehlgeschlagen", e)
                append(ChatMessage(Role.NOTICE, content = "Fehler: ${e.message}", isError = true))
            } finally {
                persist()
                emit(AgentEvent.RunStateChanged(false))
            }
        }
    }

    /** Prüft, ob sich die Regeln seit dem Chat-Start geändert haben. */
    suspend fun rulesChanged(): Boolean {
        val conv = current
        val hash = conv.frozenRulesHash ?: return false
        return RulesLoader.load(project).hash != hash
    }

    /** Übernimmt geänderte Regeln (bewusster Cache-Neuaufbau). */
    fun reloadRules() {
        // Kontext eines laufenden Agenten nicht austauschen
        if (isRunning) return
        scope.launch {
            freezeContext(current)
            persist()
            append(ChatMessage(Role.NOTICE, content = "Projektregeln neu geladen."))
        }
    }

    private suspend fun freezeContext(conv: Conversation) {
        val rules = RulesLoader.load(project)
        val context = ProjectContextBuilder.build(project)
        conv.frozenContext = buildString {
            append("# Project context\n").append(context)
            if (rules.text.isNotBlank()) append("\n\n# Project rules (follow them)\n").append(rules.text)
        }
        conv.frozenRulesHash = rules.hash
        // Übersprungene Regeldateien (gesperrt, zu groß, außerhalb des Projekts) sichtbar machen
        rules.warnings.forEach { append(ChatMessage(Role.NOTICE, content = it, isError = true)) }
    }

    private suspend fun generateTitle(conv: Conversation) {
        val firstUser = conv.messages.firstOrNull { it.role == Role.USER }?.display ?: return
        val answer = conv.messages.lastOrNull { it.role == Role.ASSISTANT && !it.content.isNullOrBlank() }?.content.orEmpty()
        val model = AssistantSettings.get().smallModel?.takeIf { it.isNotBlank() } ?: conv.model
        try {
            val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
            val body = buildJsonObject {
                put("model", model)
                put("messages", JsonArray(listOf(
                    buildJsonObject { put("role", "system"); put("content", Prompts.TITLE) },
                    buildJsonObject { put("role", "user"); put("content", "Frage: ${firstUser.take(1500)}\n\nAntwort: ${answer.take(1500)}") },
                )))
                put("max_tokens", 30)
            }
            val title = client.streamChat(body).content.trim().trim('"', '\'', '.', '#', ' ').lineSequence().firstOrNull().orEmpty()
            if (title.isNotBlank()) {
                conv.title = title.take(80)
                conv.titleGenerated = true
                persist()
                emit(AgentEvent.ConversationChanged(conv.id))
            }
        } catch (e: Exception) {
            LOG.info("Titel konnte nicht erzeugt werden: ${e.message}")
            conv.title = firstUser.lineSequence().first().take(60)
        }
    }

    // ------------------------------------------------------------ Rückfragen

    private val questionLock = Mutex()
    @Volatile
    private var questionAnswer: CompletableDeferred<QuestionResponse>? = null

    /** Offene Rückfrage des laufenden Agenten (z. B. für ein neu geöffnetes Chat-Fenster). */
    @Volatile
    var pendingQuestion: PendingQuestion? = null
        private set

    override suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = questionLock.withLock {
        val pending = PendingQuestion(UUID.randomUUID().toString(), questions)
        val answer = CompletableDeferred<QuestionResponse>()
        questionAnswer = answer
        pendingQuestion = pending
        emit(AgentEvent.QuestionAsked(pending))
        try {
            answer.await()
        } finally {
            pendingQuestion = null
            questionAnswer = null
            emit(AgentEvent.QuestionClosed(pending.id))
        }
    }

    /** Antwort aus der UI. Ignoriert veraltete Rückfragen. */
    fun answerQuestion(id: String, response: QuestionResponse) {
        if (pendingQuestion?.id == id) questionAnswer?.complete(response)
    }

    // ------------------------------------------------------------ RunHost

    override fun append(message: ChatMessage) {
        val conv = current
        val index = synchronized(conv) {
            conv.messages += message
            conv.updatedAt = System.currentTimeMillis()
            conv.messages.lastIndex
        }
        emit(AgentEvent.MessageAdded(message, index))
    }

    override fun emit(event: AgentEvent) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) listeners.forEach { it(event) }
        else app.invokeLater({ listeners.forEach { it(event) } }, project.disposed)
    }

    override fun persist() {
        val conv = current
        if (conv.messages.none { it.role == Role.USER }) return
        scope.launch(Dispatchers.IO) { synchronized(conv) { store.save(conv) } }
    }

    fun addListener(parent: Disposable, listener: (AgentEvent) -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    companion object {
        private val LOG = logger<ChatService>()
        private const val FORK_SUFFIX = " (Fork)"
        fun get(project: Project): ChatService = project.service()
    }
}
