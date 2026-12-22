package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.Prompts
import oo.assistant.agent.SubagentReports
import oo.assistant.changes.ChangeTracker
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.ContextTokens
import oo.assistant.chat.ConversationSummary
import oo.assistant.chat.Durations
import oo.assistant.chat.ResponseTimes
import oo.assistant.chat.PromptCommand
import oo.assistant.chat.PromptLibrary
import oo.assistant.chat.EditorContext
import oo.assistant.chat.Role
import oo.assistant.chat.UserQuestions
import oo.assistant.tools.AskUserTool
import oo.assistant.tools.RunSubagentsTool
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.ReasoningSupport
import oo.assistant.llm.ThinkingPhase
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.AssistantSettingsListener
import oo.assistant.settings.CredentialsStore
import oo.assistant.tools.ToolResult
import java.awt.BorderLayout
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

class ChatPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {

    private val service = ChatService.get(project)
    private val changes = ChangeTracker.get(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    private val messages = ScrollablePanel(StackLayout(JBUI.scale(ChatTheme.GAP))).apply {
        border = JBUI.Borders.empty(ChatTheme.OUTER)
        background = ChatTheme.background
    }
    /** Neuer Inhalt hält die Ansicht am Ende – nur solange der Nutzer nicht nach oben gescrollt hat. */
    private var followBottom = true
    /** Wir setzen die Scrollposition gerade selbst (kein Nutzer-Scrollen). */
    private var autoScrolling = false
    private var lastScrollValue = 0
    /** Ein Scrollen ans Ende ist bereits eingeplant. */
    private var scrollPending = false

    private val scroll = JBScrollPane(messages).apply {
        border = JBUI.Borders.empty()
        verticalScrollBar.unitIncrement = JBUI.scale(16)
        viewport.background = ChatTheme.background
        // Nur echte Positionsänderungen werten (wachsender Inhalt ändert nur das Maximum, nicht den Wert):
        // Wer nach oben scrollt, beendet das Mitscrollen; wer wieder ans Ende scrollt, aktiviert es erneut.
        verticalScrollBar.model.addChangeListener {
            val bar = verticalScrollBar
            if (bar.value == lastScrollValue) return@addChangeListener
            lastScrollValue = bar.value
            if (!autoScrolling) {
                followBottom = isAtBottom()
                maybeLoadOlder()
            }
        }
        // Mausrad nach oben sofort werten – sonst holt ein Stream-Update die (ggf. animierte) Bewegung zurück
        // Ganz oben ändert das Mausrad den Wert nicht mehr – dann direkt ältere Runden nachladen
        addMouseWheelListener { e ->
            if (e.preciseWheelRotation < 0) {
                followBottom = false
                if (verticalScrollBar.value == 0) maybeLoadOlder()
            }
        }
        // Höher gewordenes Fenster bzw. erstes Layout: evtl. passen weitere ältere Runden hinein
        viewport.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = maybeLoadOlder()
        })
    }
    /** Titel kann vom Modell stammen – nie als HTML interpretieren. */
    private val titleLabel = plainLabel().apply { border = JBUI.Borders.emptyLeft(ChatTheme.OUTER) }
    private val composer = ComposerPanel(
        project,
        onSend = { send(null) },
        onStop = { service.stop() },
        onModeChanged = { service.setMode(it); welcome?.setMode(it) },
        onModelChanged = { selectModel(it) },
        onReasoningChanged = { service.setReasoningEffort(it) },
        onEscape = { cancelEdit() },
        onSlash = { showCommands() },
    )
    private val reviewBanner = RoundedPanel(BorderLayout(JBUI.scale(8), 0), ChatTheme.RADIUS, JBColor(0xFFF4D6, 0x3B3626)).apply {
        border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H, ChatTheme.PAD_V - 2, ChatTheme.PAD_V - 2)
    }
    private val reviewHolder = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.OUTER, 0, ChatTheme.OUTER)
        add(reviewBanner, BorderLayout.CENTER)
    }

    /** Bearbeitung einer früheren Nutzernachricht: Hinweis über der Chat-Leiste. */
    private val editBanner = RoundedPanel(BorderLayout(JBUI.scale(8), 0), ChatTheme.RADIUS, JBColor(0xFFF4D6, 0x3B3626)).apply {
        border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H, ChatTheme.PAD_V - 2, ChatTheme.PAD_V - 2)
    }
    private val editHolder = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.OUTER, 0, ChatTheme.OUTER)
        add(editBanner, BorderLayout.CENTER)
    }

    /** Laufende Bearbeitung: Index der Nutzernachricht und der vorher im Eingabefeld stehende Entwurf. */
    private class EditState(
        val conversationId: String,
        val index: Int,
        val draft: String,
        val draftAttachments: List<oo.assistant.chat.AttachmentRef>,
        val draftMode: ChatMode,
    )

    private var editing: EditState? = null

    /** Startansicht des leeren Chats (null, sobald der Chat Nachrichten hat). */
    private var welcome: WelcomeView? = null

    /** Verbindung, mit der die Modellliste zuletzt geladen wurde (neu laden, wenn sie sich ändert). */
    private var modelsLoadedFor: oo.assistant.settings.LiteLlmConnection? = null
    private val userViews = HashMap<Int, UserMessageView>()
    /** Antworten mit Text je Nachrichtenindex (für die Dauer in der Fußzeile). */
    private val assistantViews = HashMap<Int, AssistantMessageView>()
    /** Antworten (Index der Nutzernachricht), deren Dauer schon angezeigt wird. */
    private val durationsShown = HashSet<Int>()
    /** Zeitpunkt der Nachricht, die einen Tool-Aufruf angefordert hat (Dauer der Sub-Agenten aus dem Verlauf). */
    private val toolCallStarts = HashMap<String, Long>()

    /** Index der ersten aufgebauten Nachricht; davor liegende werden erst beim Hochscrollen aufgebaut. */
    private var renderedFrom = 0
    /** Nachladen älterer Runden ist bereits eingeplant. */
    private var loadingOlder = false

    /** Container, in den [render] gerade einfügt: der Chat, beim Nachladen älterer Runden ein Zwischencontainer. */
    private var target: JPanel = messages

    private var streamingView: AssistantMessageView? = null
    private var pendingStreamText: String? = null
    /** Gedankengang der laufenden Antwort (leer = keiner). */
    private var pendingReasoning: String = ""
    private var pendingThinking = ThinkingPhase.NONE
    private val toolOwners = HashMap<String, ToolGroupView>()
    /** `run_subagents`-Aufrufe (Call-ID → Ansicht mit den Verläufen der Sub-Agenten). */
    private val subagentViews = HashMap<String, SubagentsView>()
    private val questionLogs = HashMap<String, QuestionLogView>()
    private val streamTimer = Timer(STREAM_MS) { flushStream() }.apply { isRepeats = false }

    /** Tool-Liste für die Beschreibung der Aufrufe (einmal pro Panel statt pro Zeile). */
    private val presenter = ToolPresenter(project)
    private val tools get() = presenter.tools

    /** Slash-Befehle (eingebaut + Prompt-Dateien); im Hintergrund aktualisiert. */
    private var commands: List<PromptCommand> = PromptLibrary.BUILTIN

    /** Laufzustand laut letztem [AgentEvent.RunStateChanged]. */
    private var running = service.isRunning
    private var reviewJob: Job? = null

    /** Komponente mit der aktuellen Chat-Markierung (Textabschnitt oder Code-Block) und ihr Chat. */
    private var chatSelectionOwner: java.awt.Component? = null
    private var chatSelectionConversation: String? = null

    private val chatInputListener = java.awt.event.AWTEventListener { e ->
        val done = when (e) {
            is java.awt.event.MouseEvent -> e.id == java.awt.event.MouseEvent.MOUSE_RELEASED && e.button == java.awt.event.MouseEvent.BUTTON1
            is java.awt.event.KeyEvent -> e.id == java.awt.event.KeyEvent.KEY_RELEASED
            else -> false
        }
        val source = e.source as? java.awt.Component
        if (done && source != null && SwingUtilities.isDescendingFrom(source, messages)) {
            // Erst nach der Verarbeitung durch die Komponente steht die Auswahl fest
            SwingUtilities.invokeLater { updateChatSelection(source) }
        }
    }

    init {
        Disposer.register(parent, this)
        background = ChatTheme.background
        add(createHeader(), BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            background = ChatTheme.background
            border = JBUI.Borders.customLineTop(ChatTheme.cardBorder)
            add(JPanel(StackLayout(0)).apply {
                isOpaque = false
                add(reviewHolder)
                add(editHolder)
            }, BorderLayout.NORTH)
            add(composer, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)

        titleLabel.font = ChatTheme.boldFont()
        composer.trackActiveFile(this)
        java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(chatInputListener, java.awt.AWTEvent.MOUSE_EVENT_MASK or java.awt.AWTEvent.KEY_EVENT_MASK)
        Disposer.register(this, composer.quota)
        service.addListener(this) { onEvent(it) }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(AssistantSettingsListener.TOPIC, AssistantSettingsListener {
            titleLabel.font = ChatTheme.boldFont()
            composer.applyFonts()
            composer.quota.refresh()
            renderConversation()
            updateReviewBanner()
            // Neu eingetragene Zugangsdaten: Modelle sofort laden
            CredentialsStore.cachedOrNull()?.let { if (it.isComplete && it != modelsLoadedFor) loadModels() }
        })
        changes.addListener(this) { SwingUtilities.invokeLater { updateReviewBanner() } }

        renderConversation()
        loadModels()
        reloadLibrary()
        composer.quota.refresh(force = false)
        updateReviewBanner()
        composer.setRunning(service.isRunning)
        service.pendingQuestion?.let { showQuestion(it) }
    }

    private fun showQuestion(pending: oo.assistant.chat.PendingQuestion) {
        composer.showQuestion(pending) { response -> service.answerQuestion(pending.id, response) }
        scrollToBottom(force = true)
    }

    // ------------------------------------------------------------------ Kopfzeile / Aktionen

    private fun createHeader(): JPanel {
        val group = DefaultActionGroup().apply {
            add(action("Neuer Chat", AllIcons.General.Add) { service.newChat() })
            add(action("Verlauf", AllIcons.Vcs.History) { showHistory() })
            add(action("Chat umbenennen", AllIcons.Actions.Edit) { renameChat() })
            add(action("Chat löschen", AllIcons.Actions.GC) { deleteChat() })
            add(action("Kontext komprimieren (/compact)", AllIcons.Actions.Collapseall) { service.compact(null) })
            addSeparator()
            add(action("Projektregeln neu laden", AllIcons.Actions.Refresh) { reloadRules() })
            add(action("Regeldatei öffnen/anlegen", AllIcons.Actions.MenuOpen) { RulesFile.openOrCreate(project) })
            add(action("Einstellungen", AllIcons.General.Settings, enabledWhileRunning = true) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "OO Assistant")
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("OOAssistantChat", group, true)
        toolbar.targetComponent = this
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineBottom(ChatTheme.cardBorder)
            add(titleLabel, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
    }

    /** Kopfzeilen-Aktion; während eines Laufs deaktiviert, sofern nicht [enabledWhileRunning]. */
    private fun action(text: String, icon: javax.swing.Icon, enabledWhileRunning: Boolean = false, run: () -> Unit) =
        object : DumbAwareAction(text, null, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabledWhileRunning || !service.isRunning
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

    private fun showHistory() {
        val items = service.history()
        if (items.isEmpty()) {
            Messages.showInfoMessage(project, "Noch keine gespeicherten Chats in diesem Projekt.", "OO Assistant")
            return
        }
        val format = SimpleDateFormat("dd.MM.yyyy HH:mm")
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle("Chat-Verlauf")
            .setRenderer(textListCellRenderer<ConversationSummary> { value ->
                noHtml("${value.title}  ·  ${format.format(Date(value.updatedAt))}  ·  ${value.messageCount} Nachrichten")
            })
            .setNamerForFiltering { it.title }
            .setItemChosenCallback { service.open(it.id) }
            .createPopup()
            .showUnderneathOf(titleLabel)
    }

    private fun renameChat() {
        val conv = service.current
        val title = Messages.showInputDialog(project, "Neuer Titel:", "Chat umbenennen", null, conv.title, null) ?: return
        if (title.isNotBlank()) service.rename(conv.id, title.trim())
    }

    private fun deleteChat() {
        val conv = service.current
        if (Messages.showYesNoDialog(project, "Chat „${conv.title}“ löschen?", "OO Assistant", null) == Messages.YES) service.delete(conv.id)
    }

    private fun reloadRules() {
        uiScope.launch {
            if (service.current.frozenContext == null || service.rulesChanged()) {
                service.reloadRules()
            } else {
                composer.statusLabel.text = "Regeln unverändert"
            }
        }
    }

    // ------------------------------------------------------------------ Senden

    /**
     * Sendet die Eingabe (bzw. [override]). Slash-Befehle werden über die Prompt-Bibliothek expandiert; ein
     * unbekannter Befehl lädt die Bibliothek einmal neu ([libraryReloaded]), bevor er als normaler Text gilt.
     */
    private fun send(override: String?, libraryReloaded: Boolean = false) {
        if (service.isRunning) return
        // Vorgegebener Text (z. B. „Plan umsetzen“) ersetzt keine bearbeitete Nachricht
        if (override != null) cancelEdit()
        val edit = editing
        val text = override ?: composer.input.text
        // Markierungen in Editoren und im Chat gehen als eigene Anhänge mit, ebenso #localChanges / #rule:name
        val selections = composer.selectionAttachments()
        val attachments = ContextTokens.merge(service.pendingAttachments, selections, ContextTokens.attachments(text))
        if (text.isBlank() && attachments.isEmpty()) return
        if (edit == null) COMPACT_COMMAND.matchEntire(text.trim())?.let { match ->
            service.compact(match.groupValues[1].trim().ifBlank { null })
            if (override == null) composer.input.text = ""
            return
        }
        val parsed = if (override == null) PromptLibrary.parse(text) else null
        val command = parsed?.let { (name, _) -> commands.firstOrNull { it.name == name } }
        if (parsed != null && command == null && parsed.first !in PromptLibrary.RESERVED) {
            if (!libraryReloaded) {
                // Neu angelegte Prompt-Datei? Bibliothek nachladen und erneut versuchen
                uiScope.launch {
                    loadLibrary()
                    if (composer.input.text == text && !service.isRunning) send(null, libraryReloaded = true)
                }
                return
            }
            composer.statusLabel.text = "Unbekannter Befehl /${parsed.first} – als Text gesendet"
        }
        composer.model?.let { service.setModel(it) }
        service.setReasoningEffort(composer.reasoningEffort)
        service.setMode(command?.mode ?: composer.mode)
        val editorContext = if (composer.includeActiveFile) editorContext() else null
        fun dispatch(replaceFrom: Int?): Boolean =
            if (command != null) service.runCommand(command, parsed.second, attachments, editorContext, replaceFrom)
            else service.send(text, attachments, editorContext, replaceFrom)
        if (edit != null) {
            // Vor dem Senden beenden: das Kürzen des Verlaufs rendert den Chat neu
            endEdit()
            if (!dispatch(edit.index)) {
                startEdit(edit.index, restoreFrom = edit)
                return
            }
            // Den vor dem Bearbeiten begonnenen Entwurf wiederherstellen
            composer.input.text = edit.draft
            service.setAttachments(edit.draftAttachments)
            selectionsSent(selections)
            return
        }
        // Nur bei Erfolg leeren – sonst (z. B. kein Modell gewählt) bleiben Text und Anhänge erhalten
        if (!dispatch(null)) return
        if (override == null) composer.input.text = ""
        service.clearAttachments()
        selectionsSent(selections)
    }

    // ------------------------------------------------------------------ Prompt-Bibliothek / Slash-Befehle

    /** Lädt Befehle, optionale Regeln und VCS-Verfügbarkeit im Hintergrund neu. */
    private fun reloadLibrary() {
        uiScope.launch { loadLibrary() }
    }

    private suspend fun loadLibrary() {
        try {
            commands = withContext(Dispatchers.IO) { PromptLibrary.load(project) }
            composer.optionalRules = withContext(Dispatchers.IO) { oo.assistant.agent.RulesLoader.load(project).scoped }
            composer.localChangesAvailable = tools.any { it.name == "vcs_diff" }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.intellij.openapi.diagnostic.logger<ChatPanel>().info("Prompt-Bibliothek nicht ladbar: ${e.message}")
        }
    }

    private sealed interface CommandEntry {
        data class Command(val command: PromptCommand) : CommandEntry
        data object Compact : CommandEntry
        data object NewPrompt : CommandEntry
    }

    /** Befehlsliste über dem Eingabefeld (nach `/` im leeren Feld); Tippen filtert. */
    private fun showCommands() {
        if (service.isRunning || editing != null) return
        val entries: List<CommandEntry> = commands.map { CommandEntry.Command(it) } + CommandEntry.Compact + CommandEntry.NewPrompt
        fun title(entry: CommandEntry): String = when (entry) {
            is CommandEntry.Command -> "/" + entry.command.name
            CommandEntry.Compact -> "/compact"
            CommandEntry.NewPrompt -> "Neuer Projekt-Prompt…"
        }
        val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(entries)
            .setRenderer(textListCellRenderer<CommandEntry> { entry ->
                val detail = when (entry) {
                    is CommandEntry.Command -> entry.command.description +
                        (entry.command.mode?.let { " · ${it.label}" } ?: "") +
                        (if (entry.command.source != PromptCommand.Source.BUILTIN) " · ${entry.command.source.label}" else "")
                    CommandEntry.Compact -> "Kontext komprimieren"
                    CommandEntry.NewPrompt -> "Datei in ${PromptLibrary.PROJECT_DIR}/ anlegen"
                }
                noHtml(title(entry) + "   " + detail)
            })
            .setNamerForFiltering { title(it) }
            .setItemChosenCallback { entry ->
                when (entry) {
                    is CommandEntry.Command -> setInput("/" + entry.command.name + " ")
                    CommandEntry.Compact -> setInput("/compact")
                    CommandEntry.NewPrompt -> {
                        composer.input.text = ""
                        createProjectPrompt()
                    }
                }
            }
            .setRequestFocus(true)
            .createPopup()
        showAbove(popup, composer.popupAnchor)
        // Liste für das nächste Mal aktualisieren (neue Prompt-Dateien)
        reloadLibrary()
    }

    private fun setInput(text: String) {
        composer.input.text = text
        composer.input.requestFocusInWindow()
        composer.input.caretPosition = composer.input.document.length
    }

    /** Fragt nach einem Namen und legt `.oo-assistant/prompts/<name>.md` mit Vorlage an (bzw. öffnet ihn). */
    private fun createProjectPrompt() {
        val name = Messages.showInputDialog(
            project,
            "Name des Befehls (Kleinbuchstaben, Ziffern, - und _). Aufruf später mit /name:",
            "Neuer Projekt-Prompt", null, "", object : com.intellij.openapi.ui.InputValidator {
                override fun checkInput(inputString: String?) = PromptLibrary.isValidName(inputString.orEmpty().trim())
                override fun canClose(inputString: String?) = checkInput(inputString)
            },
        )?.trim() ?: return
        RulesFile.openOrCreateProjectFile(project, "${PromptLibrary.PROJECT_DIR}/$name.md", PromptLibrary.template(name), "Prompt-Datei")
        reloadLibrary()
    }

    /** Gesendete Markierungen nicht erneut anbieten; die Markierung im Chat wird aufgehoben. */
    private fun selectionsSent(sent: List<oo.assistant.chat.AttachmentRef>) {
        if (sent.any { it.isChatSnippet }) clearChatSelection()
        composer.consumeSelections(sent)
    }

    // ------------------------------------------------------------------ Bearbeiten / Fork

    /**
     * Lädt die Nutzernachricht [index] zum Bearbeiten in das Eingabefeld. Der bisherige Entwurf wird
     * gemerkt und beim Abbrechen bzw. nach dem Senden wiederhergestellt.
     */
    private fun startEdit(index: Int, restoreFrom: EditState? = null) {
        if (service.isRunning) return
        val conv = service.current
        val msg = synchronized(conv) { conv.messages.getOrNull(index) }?.takeIf { it.role == Role.USER } ?: return
        val previous = restoreFrom ?: editing
        if (restoreFrom == null && previous?.index == index) {
            composer.input.requestFocusInWindow()
            return
        }
        editing?.let { userViews[it.index] }?.editing = false
        editing = EditState(
            conv.id, index,
            draft = previous?.draft ?: composer.input.text,
            draftAttachments = previous?.draftAttachments ?: service.pendingAttachments,
            draftMode = previous?.draftMode ?: composer.mode,
        )
        if (restoreFrom == null) {
            composer.input.text = msg.display ?: msg.content.orEmpty()
            service.setAttachments(msg.attachments.filter { !it.hidden }.map { it.copy(contentHash = null) })
            msg.mode?.let { composer.mode = it; service.setMode(it) }
        }
        userViews[index]?.editing = true
        showEditBanner()
        composer.input.requestFocusInWindow()
        composer.input.caretPosition = composer.input.document.length
    }

    /** Bricht die Bearbeitung ab und stellt den vorherigen Entwurf wieder her. */
    private fun cancelEdit(): Boolean {
        val edit = editing ?: return false
        endEdit()
        composer.input.text = edit.draft
        service.setAttachments(edit.draftAttachments)
        composer.mode = edit.draftMode
        service.setMode(edit.draftMode)
        return true
    }

    private fun endEdit() {
        editing?.let { userViews[it.index] }?.editing = false
        editing = null
        editHolder.isVisible = false
        editHolder.parent?.revalidate()
    }

    private fun showEditBanner() {
        editBanner.removeAll()
        editBanner.add(JBLabel(AllIcons.General.Warning).apply { verticalAlignment = JBLabel.TOP }, BorderLayout.WEST)
        editBanner.add(JBLabel(
            "<html><b>Nachricht bearbeiten</b> – beim Senden wird sie ersetzt und alle darunter liegenden Nachrichten werden gelöscht. " +
                "Dateiänderungen bleiben erhalten.</html>",
        ).apply {
            font = ChatTheme.smallFont()
            setAllowAutoWrapping(true)
        }, BorderLayout.CENTER)
        editBanner.add(FlatButton("Abbrechen", tooltip = "Bearbeitung abbrechen (Esc)", surface = 1) { cancelEdit() }, BorderLayout.EAST)
        editHolder.isVisible = true
        editHolder.parent?.revalidate()
        editBanner.repaint()
    }

    /** Nach einem Chat-Wechsel bzw. Neuaufbau: Bearbeitung beenden, wenn die Nachricht nicht mehr existiert. */
    private fun syncEdit() {
        val edit = editing ?: return
        val conv = service.current
        val msg = synchronized(conv) { conv.messages.getOrNull(edit.index) }
        if (conv.id != edit.conversationId || msg?.role != Role.USER) cancelEdit()
        else userViews[edit.index]?.editing = true
    }

    private fun forkAt(index: Int) {
        if (service.isRunning) return
        cancelEdit()
        if (service.fork(index)) composer.statusLabel.text = "Fork erstellt"
    }

    private fun selectModel(model: String) {
        service.setModel(model)
        AssistantSettings.get().chatModel = model
        updateReasoningLevels()
    }

    /**
     * Bietet nur die Reasoning-Stufen an, die das gewählte Modell unterstützt. Kann das Modell die Stufe des Chats
     * nicht, fällt die Auswahl auf „Standard“ zurück. Solange der Modellkatalog noch lädt, wird nichts verworfen.
     */
    private fun updateReasoningLevels() {
        val catalog = ModelCatalog.get()
        val model = composer.model
        val current = service.current.reasoningEffort
        var levels = ReasoningSupport.levels(model, model?.let { catalog.info(it) })
        if (catalog.models.isEmpty() && current !in levels) levels = (levels + current).sortedBy { it.ordinal }
        val effort = ReasoningSupport.sanitize(current, levels)
        composer.setReasoningLevels(levels)
        composer.reasoningEffort = effort
        if (effort != current) service.setReasoningEffort(effort)
    }

    private fun implementPlan() {
        // Zuerst: Eine abgebrochene Bearbeitung stellt den vorherigen Modus wieder her
        cancelEdit()
        composer.mode = ChatMode.CODE
        service.setMode(ChatMode.CODE)
        send(Prompts.IMPLEMENT_PLAN)
    }

    private fun editorContext(): EditorContext? {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        val file = editor.virtualFile ?: return null
        val sandbox = ProjectSandbox.get(project)
        if (!sandbox.isReadAllowed(file)) return null
        // Die Markierung geht als eigener (wegklickbarer) Anhang mit, siehe ComposerPanel.selectionAttachments
        return EditorContext(sandbox.relativePath(file), editor.caretModel.logicalPosition.line + 1)
    }

    // ------------------------------------------------------------------ Markierung im Chat

    /** Liest nach Maus- bzw. Tastatureingabe im Verlauf die Markierung aus und meldet sie an die Eingabe. */
    private fun updateChatSelection(source: java.awt.Component) {
        val editor = (com.intellij.util.ui.UIUtil.getParentOfType(com.intellij.openapi.editor.impl.EditorComponentImpl::class.java, source))?.editor
        val owner: java.awt.Component
        val selected: String?
        when {
            editor != null -> { owner = editor.contentComponent; selected = editor.selectionModel.selectedText }
            source is javax.swing.text.JTextComponent -> { owner = source; selected = source.selectedText }
            else -> { clearChatSelection(); return }
        }
        if (selected.isNullOrBlank()) {
            // Klick ohne Markierung hebt die Chat-Markierung auf
            clearChatSelection()
            return
        }
        if (owner !== chatSelectionOwner) clearSelectionIn(chatSelectionOwner)
        chatSelectionOwner = owner
        chatSelectionConversation = service.current.id
        val message = com.intellij.util.ui.UIUtil.getParentOfType(MessageSource::class.java, owner)?.sourceText
        val hint = editor?.let { message?.let { m -> oo.assistant.chat.SelectionLines.lineOf(m, it.document.text) } } ?: 1
        val lines = message?.let { oo.assistant.chat.SelectionLines.locate(it, selected, hint) }
        composer.setChatSelection(oo.assistant.chat.AttachmentRef(
            path = "", startLine = lines?.first, endLine = lines?.last,
            chat = oo.assistant.chat.ChatSnippet(service.current.title, selected),
        ))
    }

    private fun clearChatSelection() {
        clearSelectionIn(chatSelectionOwner)
        chatSelectionOwner = null
        chatSelectionConversation = null
        composer.setChatSelection(null)
    }

    private fun clearSelectionIn(owner: java.awt.Component?) {
        when (owner) {
            is javax.swing.text.JTextComponent -> when (val caret = owner.caret) {
                is KeepSelectionCaret -> caret.clearSelectionQuietly()
                null -> {}
                else -> caret.dot = caret.dot
            }
            is com.intellij.openapi.editor.impl.EditorComponentImpl -> owner.editor.selectionModel.removeSelection()
        }
    }

    // ------------------------------------------------------------------ Darstellung

    private fun renderConversation() {
        messages.removeAll()
        loadingOlder = false
        toolOwners.clear()
        subagentViews.clear()
        questionLogs.clear()
        userViews.clear()
        assistantViews.clear()
        durationsShown.clear()
        toolCallStarts.clear()
        streamingView = null
        welcome = null
        val conv = service.current
        titleLabel.text = conv.title
        composer.mode = conv.mode
        val model = conv.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() }
        if (model.isNotBlank()) composer.model = model
        updateReasoningLevels()
        if (conv.messages.isEmpty()) messages.add(welcomeView())
        val history = synchronized(conv) { conv.messages.toList() }
        // Große Chats: nur die letzten Runden sofort aufbauen, ältere beim Hochscrollen (siehe loadOlder)
        renderedFrom = ChatWindowing.chunkStart(history, history.size)
        renderRange(history, renderedFrom, history.size)
        if (!service.isRunning) stopRunningViews()
        updateContinueButtons()
        messages.revalidate()
        messages.repaint()
        scrollToBottom(force = true)
        SwingUtilities.invokeLater { maybeLoadOlder() }
    }

    /** Baut die Nachrichten [from] bis [to] (exklusiv) in [target] auf, samt Dauer abgeschlossener Antworten. */
    private fun renderRange(history: List<ChatMessage>, from: Int, to: Int) {
        // Dauer jeder abgeschlossenen Antwort direkt hinter ihrer letzten Nachricht (eine laufende ist noch offen)
        val open = if (service.isRunning) history.indexOfLast { it.role == Role.USER && it.runId == null } else -1
        val turns = ResponseTimes.turns(history).filter { it.userIndex != open }.associateBy { it.endIndex }
        for (i in from until to) {
            render(history[i], live = false, index = i)
            turns[i]?.let { showDuration(it) }
        }
    }

    // ------------------------------------------------------------------ Ältere Nachrichten nachladen

    /** Steht die Ansicht (fast) oben und gibt es noch nicht aufgebaute Nachrichten, die nächsten davor aufbauen. */
    private fun maybeLoadOlder() {
        if (renderedFrom <= 0 || loadingOlder) return
        // Noch nicht ausgelegt (Tool-Fenster verborgen): später, sobald der Viewport eine Größe hat
        if (scroll.viewport.height <= 0 || scroll.verticalScrollBar.value > scroll.viewport.height) return
        loadingOlder = true
        SwingUtilities.invokeLater {
            loadingOlder = false
            if (renderedFrom > 0 && scroll.verticalScrollBar.value <= scroll.viewport.height) loadOlder()
        }
    }

    /**
     * Baut die Runden vor [renderedFrom] auf und fügt sie oben ein. Die Scrollposition wird um die neue Höhe
     * verschoben, damit der sichtbare Inhalt an seinem Platz bleibt.
     */
    private fun loadOlder() {
        if (renderedFrom <= 0) return
        val conv = service.current
        val history = synchronized(conv) { conv.messages.toList() }
        val to = renderedFrom.coerceAtMost(history.size)
        val from = ChatWindowing.chunkStart(history, to)
        val chunk = JPanel(StackLayout(0))
        target = chunk
        try {
            renderRange(history, from, to)
        } finally {
            target = messages
        }
        // Ältere Runden sind abgeschlossen: nichts davon als laufend anzeigen
        for (c in chunk.components) when (c) {
            is ToolGroupView -> c.stopRunning()
            is SubagentsView -> c.stopRunning()
            is QuestionLogView -> c.stopRunning()
        }
        val bar = scroll.verticalScrollBar
        val oldValue = bar.value
        val oldHeight = messages.height
        val views = chunk.components.toList()
        chunk.removeAll()
        renderedFrom = from
        views.forEachIndexed { k, c -> messages.add(c, k) }
        updateContinueButtons()
        messages.revalidate()
        scroll.validate()
        autoScrolling = true
        try {
            bar.value = oldValue + (messages.height - oldHeight)
        } finally {
            autoScrolling = false
        }
        lastScrollValue = bar.value
        messages.repaint()
        // Noch immer oben (kurze Runden): weiter nachladen
        SwingUtilities.invokeLater { maybeLoadOlder() }
    }

    private fun welcomeView(): WelcomeView = WelcomeView(
        projectName = project.name,
        mode = composer.mode,
        // Ungeladene Zugangsdaten zählen nicht als fehlend: loadModels() lädt sie und aktualisiert die Ansicht
        configured = CredentialsStore.cachedOrNull()?.isComplete,
        onOpenSettings = { ShowSettingsUtil.getInstance().showSettingsDialog(project, "OO Assistant") },
        onModeSelected = { mode ->
            composer.mode = mode
            service.setMode(mode)
            welcome?.setMode(mode)
        },
        onPrompt = { prompt ->
            composer.input.text = prompt
            composer.input.requestFocusInWindow()
            composer.input.caretPosition = composer.input.document.length
        },
    ).also { welcome = it }

    private fun render(msg: ChatMessage, live: Boolean, index: Int) {
        when (msg.role) {
            Role.USER -> {
                if (messages.componentCount == 1 && messages.getComponent(0) !is UserMessageView && service.current.messages.size <= 2) {
                    messages.removeAll()
                    welcome = null
                }
                val view = UserMessageView(
                    project, msg.display ?: msg.content.orEmpty(), msg.attachments.filter { !it.hidden }, msg.mode,
                    onEdit = { startEdit(index) },
                    onFork = { forkAt(index) },
                    canAct = { !service.isRunning },
                )
                view.editing = editing?.index == index
                userViews[index] = view
                target.add(view)
            }
            Role.ASSISTANT -> {
                // Nur eine live hinzugefügte Antwort übernimmt die Stream-Ansicht (nicht beim Nachladen älterer Runden)
                val view = (if (live) streamingView else null)
                    ?: AssistantMessageView(project, { implementPlan() }, { ReportExport.save(project, it) }).also { target.add(it) }
                if (live) {
                    streamingView = null
                    pendingStreamText = null
                    pendingReasoning = ""
                }
                view.finish(msg)
                if (!msg.content.isNullOrBlank()) assistantViews[index] = view
                foldToolOnlyReply(project, view, msg, grouped = msg.toolCalls.firstOrNull()?.name !in UNGROUPED_TOOLS)
                for (call in msg.toolCalls) {
                    toolCallStarts[call.id] = msg.createdAt
                    // Rückfragen stehen einzeln im Verlauf (mit Antworten), alles andere wird gruppiert
                    val questions = if (call.name == AskUserTool.NAME) presenter.args(call)?.let { runCatching { UserQuestions.parse(it) }.getOrNull() } else null
                    if (questions != null) {
                        questionLogs[call.id] = QuestionLogView(questions).also { target.add(it) }
                        continue
                    }
                    // Sub-Agenten: eigene Ansicht, darunter eingerückt der Verlauf jedes Sub-Agenten
                    if (call.name == RunSubagentsTool.NAME) {
                        subagentViews[call.id] = SubagentsView(project, presenter, call, collapsed = !live).also { target.add(it) }
                        continue
                    }
                    // Aufeinanderfolgende Tool-Aufrufe (auch über mehrere Antworten ohne Text) landen in einer Gruppe
                    val group = (target.components.lastOrNull { it.isVisible } as? ToolGroupView) ?: ToolGroupView().also { target.add(it) }
                    group.add(call) { presenter.describe(call) to presenter.icon(call) }
                    toolOwners[call.id] = group
                }
            }
            Role.TOOL -> {
                val id = msg.toolCallId
                if (id != null) {
                    // Sub-Agenten aus dem Verlauf: Kurzfassung samt Dauer aus Text und Zeitstempeln wiederherstellen
                    val summary = if (msg.toolName == RunSubagentsTool.NAME && !msg.isError) {
                        toolCallStarts[id]?.let { SubagentReports.summaryOf(msg.content.orEmpty(), msg.createdAt - it) }
                    } else {
                        null
                    }
                    val result = ToolResult(msg.content.orEmpty(), msg.isError, summary)
                    toolOwners[id]?.setResult(id, result, onlyIfMissing = live)
                    subagentViews[id]?.setResult(result, msg.subagents, onlyIfMissing = live)
                    questionLogs[id]?.setResult(result, onlyIfMissing = live)
                }
            }
            Role.NOTICE -> {
                val compaction = msg.compaction
                target.add(
                    if (compaction != null) CompactionView(project, msg.content.orEmpty(), compaction)
                    else NoticeView(msg.content.orEmpty(), msg.isError, index, onContinue = if (msg.continueHint) ({ send(CONTINUE_TEXT) }) else null),
                )
            }
        }
        target.revalidate()
    }

    /** Graue Gesamtdauer am Ende einer Antwort: in der Fußzeile der Textantwort, sonst als eigene Zeile. */
    private fun showDuration(turn: ResponseTimes.Turn) {
        if (!durationsShown.add(turn.userIndex)) return
        val text = "Dauer " + Durations.format(turn.durationMs)
        val tooltip = "Gesamtdauer der Antwort – gesendet ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss").format(Date(turn.startedAt))}, " +
            "fertig ${SimpleDateFormat("HH:mm:ss").format(Date(turn.endedAt))}"
        val view = assistantViews[turn.endIndex]
        if (view != null && view.isVisible) view.setDuration(text, tooltip) else target.add(DurationView(text, tooltip))
        target.revalidate()
    }

    /** Nach einem Lauf: Dauer der letzten Antwort anzeigen (sofern der Lauf eine Antwort war, keine Komprimierung o. Ä.). */
    private fun showLastDuration() {
        val conv = service.current
        val turn = ResponseTimes.turns(synchronized(conv) { conv.messages.toList() }).lastOrNull() ?: return
        if (turn.userIndex in durationsShown) return
        showDuration(turn)
        scrollToBottom()
    }

    /** „Weiter“ nur am letzten Eintrag des Chats und nur, solange kein Lauf aktiv ist. */
    private fun updateContinueButtons() {
        val conv = service.current
        val lastIndex = synchronized(conv) { conv.messages.lastIndex }
        for (c in messages.components) {
            if (c is NoticeView) c.setContinueAvailable(!running && c.index == lastIndex)
        }
    }

    /** Die laufende Stream-Ansicht zeigt schon etwas (Text oder Gedankengang). */
    private fun hasPendingStream(): Boolean = !pendingStreamText.isNullOrBlank() || pendingReasoning.isNotBlank()

    private fun toolGroups(): List<ToolGroupView> = messages.components.filterIsInstance<ToolGroupView>()

    /** Lauf beendet: offene Tool-Aufrufe und Rückfragen nicht mehr als laufend anzeigen. */
    private fun stopRunningViews() {
        toolGroups().forEach { it.stopRunning() }
        messages.components.filterIsInstance<AssistantMessageView>().forEach { it.stopThinking() }
        subagentViews.values.forEach { it.stopRunning() }
        questionLogs.values.forEach { it.stopRunning() }
    }

    private fun onEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.ConversationChanged -> {
                // Markierung aus einem anderen Chat nicht mitsenden (gleicher Chat: Titel o. Ä. geändert – bleibt)
                if (chatSelectionConversation != null && chatSelectionConversation != event.conversationId) clearChatSelection()
                renderConversation()
                syncEdit()
            }
            is AgentEvent.MessageAdded -> {
                if (event.message.role == Role.ASSISTANT) flushStream()
                // Auch über Editor-Aktionen gesendete Markierungen nicht erneut als Chip anbieten
                if (event.message.role == Role.USER) {
                    event.message.attachments.filter { it.selection }.takeIf { it.isNotEmpty() }
                        ?.let { sent -> composer.consumeSelections(sent.map { it.copy(contentHash = null) }) }
                }
                render(event.message, live = true, index = event.index)
                updateContinueButtons()
                // Eigene Nachricht: immer ans Ende springen und wieder mitscrollen
                scrollToBottom(force = event.message.role == Role.USER)
            }
            is AgentEvent.StreamStarted -> {
                // Wiederholte Anfrage (z. B. nach Komprimierung): leere Ansicht des Fehlversuchs entfernen
                streamingView?.let { if (!hasPendingStream()) messages.remove(it) }
                pendingStreamText = null
                pendingReasoning = ""
                pendingThinking = ThinkingPhase.NONE
                val view = AssistantMessageView(project, { implementPlan() }, { ReportExport.save(project, it) })
                if (event.thinkingExpected) view.setReasoning("", ThinkingPhase.RUNNING)
                streamingView = view
                messages.add(view)
                messages.revalidate()
                scrollToBottom()
            }
            is AgentEvent.StreamDelta -> {
                pendingStreamText = event.fullText
                pendingReasoning = event.reasoning
                pendingThinking = event.thinking
                if (!streamTimer.isRunning) streamTimer.start()
            }
            is AgentEvent.ToolStarted -> {}
            is AgentEvent.ToolFinished -> {
                toolOwners[event.call.id]?.setResult(event.call.id, event.result)
                subagentViews[event.call.id]?.setResult(event.result, event.result.subagents)
                questionLogs[event.call.id]?.setResult(event.result)
                scrollToBottom()
            }
            is AgentEvent.SubagentProgress -> {
                subagentViews[event.callId]?.setProgress(event.summary, event.agents)
                if (running) composer.statusLabel.text = "Sub-Agenten: " + event.summary
                scrollToBottom()
            }
            is AgentEvent.Subagent -> {
                subagentViews[event.callId]?.onSubagentEvent(event.index, event.event)
                scrollToBottom()
            }
            is AgentEvent.QuestionAsked -> showQuestion(event.question)
            is AgentEvent.QuestionClosed -> composer.hideQuestion(event.id)
            is AgentEvent.RunStateChanged -> {
                running = event.running
                composer.setRunning(event.running)
                if (!event.running) {
                    flushStream()
                    streamingView?.let { if (!hasPendingStream()) messages.remove(it) else it.stopThinking() }
                    streamingView = null
                    stopRunningViews()
                    showLastDuration()
                    composer.hideQuestion()
                    composer.statusLabel.text = composer.statusLabel.text.takeIf { it.startsWith("Kontext") }
                    updateReviewBanner()
                    composer.quota.refresh()
                    titleLabel.text = service.current.title
                    reloadLibrary()
                } else {
                    cancelEdit()
                    composer.statusLabel.text = "Arbeitet…"
                }
                updateContinueButtons()
            }
            is AgentEvent.UsageUpdated -> {
                val cache = if (event.last.promptTokens > 0) " · Cache ${(event.last.cacheHitRate * 100).toInt()}%" else ""
                composer.statusLabel.text = "Kontext ${event.contextTokens / 1000}k/${event.maxContextTokens / 1000}k$cache"
            }
            is AgentEvent.Status -> composer.statusLabel.text = event.text ?: ""
            AgentEvent.AttachmentsChanged -> composer.refreshChips()
            // Modus von außen geändert (z. B. „Auswahl erklären“): nur die Anzeige nachziehen, kein Rückruf an den Service
            is AgentEvent.ModeChanged -> {
                if (composer.mode != event.mode) composer.mode = event.mode
                welcome?.setMode(event.mode)
            }
        }
    }

    private fun flushStream() {
        val text = pendingStreamText ?: return
        val view = streamingView ?: return
        val start = System.nanoTime()
        view.setMarkdown(text)
        view.setReasoning(pendingReasoning, pendingThinking)
        // Lange Antworten kosten je Aktualisierung mehr: seltener aktualisieren, damit der EDT (Scrollen) frei bleibt
        streamTimer.initialDelay = adaptiveDelay(start, STREAM_MS)
        messages.revalidate()
        scrollToBottom()
    }

    /**
     * Abstand zum unteren Ende, bis zu dem die Ansicht als „unten“ gilt und neuem Inhalt folgt.
     * Bewusst kleiner als ein Mausrad-Schritt, damit schon ein Schritt nach oben das Mitscrollen beendet.
     */
    private val followThreshold get() = JBUI.scale(24)

    private fun isAtBottom(): Boolean {
        val bar = scroll.verticalScrollBar
        return bar.value + bar.visibleAmount >= bar.maximum - followThreshold
    }

    /**
     * Bei neuem Inhalt ans Ende scrollen – aber nur, solange der Nutzer unten steht ([followBottom]).
     * [force] (neuer Chat, eigene Nachricht, Rückfrage) springt immer ans Ende und aktiviert das Mitscrollen wieder.
     */
    private fun scrollToBottom(force: Boolean = false) {
        if (force) followBottom = true
        if (!followBottom) return
        // Viele Ereignisse kurz hintereinander (Sub-Agenten): nur einmal auslegen und scrollen
        if (scrollPending) return
        scrollPending = true
        SwingUtilities.invokeLater {
            scrollPending = false
            // Inzwischen weggescrollt: Position des Nutzers nicht überschreiben
            if (!followBottom) return@invokeLater
            messages.validate()
            val bar = scroll.verticalScrollBar
            autoScrolling = true
            try {
                bar.value = bar.maximum
            } finally {
                autoScrolling = false
            }
            lastScrollValue = bar.value
        }
    }

    // ------------------------------------------------------------------ Review-Banner

    private fun updateReviewBanner() {
        // Nur der letzte Aufruf zählt (Änderungen kommen oft in schneller Folge)
        reviewJob?.cancel()
        reviewJob = uiScope.launch {
            val pending = changes.pendingChanges()
            reviewBanner.removeAll()
            if (pending.isEmpty() || service.isRunning) {
                reviewHolder.isVisible = false
                reviewHolder.parent?.revalidate()
                return@launch
            }
            val added = pending.sumOf { it.added }
            val removed = pending.sumOf { it.removed }
            reviewBanner.add(JBLabel("${pending.size} Datei(en) geändert  +$added −$removed", AllIcons.Actions.Diff, JBLabel.LEFT).apply {
                font = ChatTheme.smallFont()
                iconTextGap = JBUI.scale(6)
            }, BorderLayout.CENTER)
            reviewBanner.add(JPanel(HorizontalLayout(JBUI.scale(4))).apply {
                isOpaque = false
                add(FlatButton("Review", tooltip = "Änderungen im Diff prüfen", surface = 1, filled = true) { openReview() })
                add(iconButton(AllIcons.Actions.Checked, "Alle übernehmen", surface = 1) { uiScope.launch { changes.acceptAll() } })
                add(iconButton(AllIcons.Actions.Rollback, "Alle verwerfen", surface = 1) {
                    if (Messages.showYesNoDialog(project, "Alle ${pending.size} Änderungen des Agenten verwerfen?", "OO Assistant", null) == Messages.YES) {
                        uiScope.launch { changes.rejectAll() }
                    }
                })
            }, BorderLayout.EAST)
            reviewHolder.isVisible = true
            reviewHolder.parent?.revalidate()
            reviewBanner.repaint()
        }
    }
    private fun openReview() {
        ReviewDialog(project, null).show()
    }

    private fun loadModels() {
        uiScope.launch {
            try {
                val connection = withContext(Dispatchers.IO) { CredentialsStore.load() }
                welcome?.setConfigured(connection.isComplete)
                if (!connection.isComplete) return@launch
                val models = withContext(Dispatchers.IO) { ModelCatalog.get().refresh() }
                modelsLoadedFor = connection
                composer.setModels(models)
                val target = composer.model ?: AssistantSettings.get().chatModel?.takeIf { it.isNotBlank() } ?: models.firstOrNull()
                if (target != null) {
                    composer.model = target
                    service.setModel(target)
                }
                updateReasoningLevels()
            } catch (e: Exception) {
                // Nach einem Wechsel der Verbindung keine Modelle des alten Proxys mehr anbieten
                composer.setModels(ModelCatalog.get().models)
                composer.statusLabel.text = "Modelle nicht ladbar"
                composer.statusLabel.toolTipText = e.message?.let { noHtml(it) }
            }
        }
    }

    override fun dispose() {
        java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(chatInputListener)
        streamTimer.stop()
        uiScope.cancel()
    }

    private companion object {
        /** Mindestabstand der Aktualisierungen einer gestreamten Antwort. */
        const val STREAM_MS = 70

        /** Aufrufe mit eigener Ansicht statt einer Zeile in der Tool-Karte. */
        val UNGROUPED_TOOLS = setOf(AskUserTool.NAME, RunSubagentsTool.NAME)

        /** Text des „Weiter“-Buttons unter Hinweisen zu unterbrochenen Läufen. */
        const val CONTINUE_TEXT = "Weiter"

        /** `/compact [Fokus]` – manuelle Komprimierung mit optionalen Anweisungen (wie in Claude Code). */
        val COMPACT_COMMAND = Regex("""^/(?:compact|komprimieren)(?:\s+([\s\S]*))?$""", RegexOption.IGNORE_CASE)
    }
}
