package oo.assistant.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.AgentRunner
import oo.assistant.agent.ContextManager
import oo.assistant.agent.ProjectContextBuilder
import oo.assistant.agent.Prompts
import oo.assistant.agent.RuleInjection
import oo.assistant.agent.RulesLoader
import oo.assistant.agent.RunHost
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.LlmException
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.ReasoningEffort
import oo.assistant.llm.Usage
import oo.assistant.llm.UtilityRequest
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
class ChatService(private val project: Project, private val scope: CoroutineScope) {

    private val store = HistoryStore(project)
    private val listeners = CopyOnWriteArrayList<(AgentEvent) -> Unit>()
    private val readCaches = ConcurrentHashMap<String, ReadCache>()

    @Volatile
    var current: Conversation = Conversation(model = AssistantSettings.get().chatModel.orEmpty())
        private set

    @Volatile
    private var job: Job? = null

    /**
     * Läuft noch etwas? Auch nach [stop], bis der Lauf wirklich beendet ist: Ein Tool kann noch schreiben, der Lauf
     * speichert noch – bis dahin darf weder ein neuer Lauf starten noch der Chat gewechselt werden.
     */
    val isRunning: Boolean get() = job?.isCompleted == false

    init {
        scope.launch(Dispatchers.IO) {
            store.cleanup(AssistantSettings.get().historyRetentionDays)
            // Bilder, auf die kein gespeicherter Chat mehr verweist (gelöschte bzw. abgelaufene Chats)
            ImageStore.prune(project, store.referencedImageIds())
        }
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
        persist(fork)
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
        pending.removeIf { it.sameTarget(ref) }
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
     * samt allen folgenden Nachrichten vorher gelöscht. [prompt] ersetzt den Text für das Modell (z. B. ein
     * expandierter Slash-Befehl), angezeigt wird weiterhin [text]. Liefert `false`, wenn nichts gesendet wurde.
     */
    fun send(
        text: String,
        attachments: List<AttachmentRef>,
        editor: EditorContext?,
        replaceFrom: Int? = null,
        prompt: String? = null,
    ): Boolean {
        if (isRunning || (text.isBlank() && attachments.isEmpty())) return false
        val conv = current
        val mode = conv.mode
        val model = conv.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() }
        if (model.isBlank()) {
            append(ChatMessage(Role.NOTICE, content = "Kein Modell gewählt. Bitte ein Modell auswählen oder in den Einstellungen festlegen.", isError = true))
            return false
        }
        if (attachments.any { it.image != null } && ModelCatalog.get().info(model)?.supportsVision == false) {
            append(ChatMessage(Role.NOTICE, content = "Das Modell $model verarbeitet laut LiteLLM keine Bilder. Bitte ein Modell mit Bildunterstützung wählen oder die Bilder entfernen.", isError = true))
            return false
        }
        if (replaceFrom != null && !truncateFrom(conv, replaceFrom)) return false
        conv.model = model
        val host = ConversationHost(conv)
        startRun {
            try {
                if (conv.frozenContext == null) freezeContext(conv)
                val previous = synchronized(conv) { conv.messages.flatMap { it.attachments } }
                val scopedRules = RulesLoader.load(project).scoped
                val composed = ContextComposer.compose(
                    project, mode, prompt ?: text, attachments, editor, previous,
                    rules = scopedRules, injectedRules = RuleInjection.injectedNames(conv),
                )
                composed.warnings.forEach { host.append(ChatMessage(Role.NOTICE, content = it, isError = true)) }
                host.append(ChatMessage(Role.USER, content = composed.content, display = text, attachments = composed.attachments, mode = mode))
                host.persist()
                AgentRunner(project, conv, mode, model, readCaches.getOrPut(conv.id) { ReadCache() }, host).run()
                if (!conv.titleGenerated) generateTitle(conv)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Senden fehlgeschlagen", e)
                host.append(ChatMessage(Role.NOTICE, content = "Fehler: ${e.message}", isError = true))
            } finally {
                host.persist()
            }
        }
        return true
    }

    /** Startet einen Lauf; [AgentEvent.RunStateChanged] `false` folgt erst, wenn er ganz beendet ist (siehe [isRunning]). */
    private fun startRun(block: suspend () -> Unit) {
        val run = scope.launch(start = CoroutineStart.LAZY) {
            emit(AgentEvent.RunStateChanged(true))
            block()
        }
        job = run
        run.invokeOnCompletion { emit(AgentEvent.RunStateChanged(false)) }
        run.start()
    }

    fun stop() {
        job?.cancel()
    }

    /**
     * Führt einen Slash-Befehl aus: wechselt ggf. in dessen Modus und sendet den expandierten Prompt.
     * Im Verlauf erscheint `/name Zusatztext`.
     */
    fun runCommand(
        command: PromptCommand,
        arguments: String,
        attachments: List<AttachmentRef>,
        editor: EditorContext?,
        replaceFrom: Int? = null,
    ): Boolean {
        if (isRunning) return false
        command.mode?.let { setMode(it) }
        val display = ("/" + command.name + " " + arguments.trim()).trim()
        return send(display, attachments, editor, replaceFrom, prompt = command.expand(arguments))
    }

    /**
     * Editor-Aktion: Befehl auf eine Markierung bzw. – ohne Markierung – auf das Symbol an der Cursorposition
     * (umschließende Methode/Klasse) anwenden. Die Symbolsuche läuft im Hintergrund.
     */
    fun runCommandOnCode(command: PromptCommand, arguments: String, target: CodeTarget): Boolean =
        runCommandAsync(command, arguments, EditorContext(target.path, target.caretLine)) {
            listOfNotNull(target.selection ?: EditorTargets.enclosingSymbol(project, target.path, target.caretLine))
        }

    /**
     * Startet einen Befehl, dessen Kontext erst im Hintergrund ermittelt wird (Symbol am Cursor, Diffs aus der
     * Versionsverwaltung). Wirft [prepare] eine Exception, erscheint deren Text als Hinweis im Chat.
     */
    fun runCommandAsync(
        command: PromptCommand,
        arguments: String,
        editor: EditorContext? = null,
        prepare: suspend () -> List<AttachmentRef>,
    ): Boolean {
        if (isRunning) return false
        scope.launch {
            val refs = try {
                prepare()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.info("Kontext für /${command.name} nicht ermittelbar", e)
                withContext(Dispatchers.EDT) {
                    append(ChatMessage(Role.NOTICE, content = e.message ?: "Kontext konnte nicht ermittelt werden.", isError = true))
                }
                return@launch
            }
            withContext(Dispatchers.EDT) {
                // Läuft inzwischen etwas anderes? Sonst meldet send() Probleme (z. B. kein Modell) selbst im Chat.
                if (isRunning) {
                    append(ChatMessage(Role.NOTICE, content = "Es läuft bereits eine Anfrage – bitte warten oder abbrechen.", isError = true))
                } else {
                    runCommand(command, arguments, refs, editor)
                }
            }
        }
        return true
    }

    /**
     * Neuer Chat mit einer bereits beantworteten Anfrage (z. B. Ergebnis der Commit-Prüfung), damit der Nutzer
     * dort nachfragen kann. [prompt] und [attachments] werden wie eine normale Nachricht aufbereitet.
     */
    fun openAnswered(title: String, display: String, prompt: String, attachments: List<AttachmentRef>, answer: String, model: String): Boolean {
        if (isRunning) return false
        scope.launch {
            val composed = ContextComposer.compose(project, ChatMode.ASK, prompt, attachments, null, emptyList())
            withContext(Dispatchers.EDT) {
                if (isRunning) return@withContext
                newChat()
                val conv = current
                conv.title = title
                conv.titleGenerated = true
                if (model.isNotBlank()) conv.model = model
                setMode(ChatMode.ASK)
                append(ChatMessage(Role.USER, content = composed.content, display = display, attachments = composed.attachments, mode = ChatMode.ASK))
                append(ChatMessage(Role.ASSISTANT, content = answer))
                persist(conv)
                emit(AgentEvent.ConversationChanged(conv.id))
            }
        }
        return true
    }

    /**
     * Bild im Hintergrund aufbereiten (verkleinern, speichern) und als Anhang ins Eingabefeld legen.
     * [onDone] erhält im EDT `null` bzw. eine Fehlermeldung.
     */
    fun attachImage(load: () -> ImageRef, onDone: (String?) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(load())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.info("Bild konnte nicht angehängt werden", e)
                    Result.failure(e)
                }
            }
            withContext(Dispatchers.EDT) {
                result.fold(
                    onSuccess = { ref ->
                        if (pending.count { it.image != null } >= ImageStore.MAX_IMAGES_PER_MESSAGE) {
                            onDone("Höchstens ${ImageStore.MAX_IMAGES_PER_MESSAGE} Bilder pro Nachricht.")
                        } else {
                            addAttachment(AttachmentRef("", image = ref))
                            onDone(null)
                        }
                    },
                    onFailure = { onDone("Bild nicht übernommen: ${it.message ?: it.javaClass.simpleName}") },
                )
            }
        }
    }

    /**
     * „Anwenden“ an einem Codeblock: lässt den Agenten (Code-Modus) den Block in [targetPath] einarbeiten –
     * bzw. eine passende Datei selbst wählen, wenn [targetPath] fehlt. Die Änderung landet im Review.
     */
    fun applyCodeBlock(code: String, language: String, targetPath: String?): Boolean {
        if (isRunning) return false
        setMode(ChatMode.CODE)
        val snippet = AttachmentRef("", chat = ChatSnippet(language.ifBlank { "code" }, code, SnippetOrigin.CODE_BLOCK))
        val display = if (targetPath != null) "Codeblock in `$targetPath` übernehmen" else "Codeblock übernehmen"
        val prompt = buildString {
            append("Übernimm den angehängten Codeblock ")
            append(if (targetPath != null) "in `$targetPath`" else "in die passende Datei (bestimme sie aus dem Verlauf; im Zweifel ask_user)")
            append(". Arbeite ihn passend in den vorhandenen Code ein und übernimm nur die gezeigten Änderungen – nichts anderes umbauen. ")
            append("Ist der Block nur ein Ausschnitt, ersetze die entsprechende Stelle; Platzhalter wie `...` oder `// …` stehen für unveränderten Code. ")
            append("Existiert die Datei nicht, lege sie an. Prüfe danach mit get_problems.")
        }
        return send(display, listOf(snippet), null, prompt = prompt)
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
        val host = ConversationHost(conv)
        startRun {
            try {
                val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
                val overhead = ContextManager.overheadTokens(conv.frozenContext, ToolRegistry.definitions(ToolRegistry.tools(project)))
                val done = ContextManager.runCompaction(conv, host, client, model, overhead, manual = true, instructions = instructions)
                if (done != null) readCaches[conv.id]?.clear()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Komprimierung fehlgeschlagen", e)
                host.append(ChatMessage(Role.NOTICE, content = "Fehler: ${e.message}", isError = true))
            } finally {
                host.persist()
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
        val conv = current
        scope.launch {
            freezeContext(conv)
            persist(conv)
            append(conv, ChatMessage(Role.NOTICE, content = "Projektregeln neu geladen."))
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
        rules.warnings.forEach { append(conv, ChatMessage(Role.NOTICE, content = it, isError = true)) }
    }

    private suspend fun generateTitle(conv: Conversation) {
        val firstUser = conv.messages.firstOrNull { it.role == Role.USER }?.display ?: return
        val answer = conv.messages.lastOrNull { it.role == Role.ASSISTANT && !it.content.isNullOrBlank() }?.content.orEmpty()
        val model = AssistantSettings.get().smallModel?.takeIf { it.isNotBlank() } ?: conv.model
        try {
            val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
            val body = UtilityRequest.body(
                model, Prompts.TITLE, "Frage: ${firstUser.take(1500)}\n\nAntwort: ${answer.take(1500)}",
                maxTokens = TITLE_MAX_TOKENS, reasoning = false,
            )
            val title = client.streamChat(body).content.trim().trim('"', '\'', '.', '#', ' ').lineSequence().firstOrNull().orEmpty()
            if (title.isBlank()) throw LlmException("Leere Antwort")
            conv.title = title.take(80)
            conv.titleGenerated = true
            persist(conv)
            if (conv === current) emit(AgentEvent.ConversationChanged(conv.id))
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

    private suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = questionLock.withLock {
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

    // ------------------------------------------------------------ Verlauf und Ereignisse

    /** Gegenstelle eines Laufs: schreibt immer in den Chat, für den er gestartet wurde. */
    private inner class ConversationHost(private val conv: Conversation) : RunHost {
        override fun append(message: ChatMessage) = append(conv, message)
        override fun emit(event: AgentEvent) {
            if (conv === current) this@ChatService.emit(event)
        }
        override fun persist() = persist(conv)
        override suspend fun askUser(questions: List<UserQuestion>): QuestionResponse = this@ChatService.askUser(questions)
    }

    private fun append(message: ChatMessage) = append(current, message)

    private fun append(conv: Conversation, message: ChatMessage) {
        val index = synchronized(conv) {
            conv.messages += message
            conv.updatedAt = System.currentTimeMillis()
            conv.messages.lastIndex
        }
        if (conv === current) emit(AgentEvent.MessageAdded(message, index))
    }

    private fun emit(event: AgentEvent) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) listeners.forEach { it(event) }
        else app.invokeLater({ listeners.forEach { it(event) } }, project.disposed)
    }

    private fun persist(conv: Conversation) {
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
        /** Großzügig: Reasoning-Modelle verbrauchen einen Teil davon, bevor der Titel kommt. */
        private const val TITLE_MAX_TOKENS = 4_000
        fun get(project: Project): ChatService = project.service()
    }
}
