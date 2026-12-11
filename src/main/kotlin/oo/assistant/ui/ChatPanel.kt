package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.JBColor
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.Prompts
import oo.assistant.changes.ChangeTracker
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.ConversationSummary
import oo.assistant.chat.EditorContext
import oo.assistant.chat.Role
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.StreamAccumulator
import oo.assistant.llm.ToolCall
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.CredentialsStore
import oo.assistant.tools.ToolRegistry
import oo.assistant.tools.ToolResult
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

class ChatPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {

    private val service = ChatService.get(project)
    private val changes = ChangeTracker.get(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    private val messages = ScrollablePanel(StackLayout(JBUI.scale(10))).apply {
        border = JBUI.Borders.empty(10)
        background = UIUtil.getListBackground()
    }
    private val scroll = JBScrollPane(messages).apply {
        border = JBUI.Borders.empty()
        verticalScrollBar.unitIncrement = JBUI.scale(16)
    }
    private val titleLabel = JBLabel().apply { font = JBFont.label().asBold(); border = JBUI.Borders.empty(0, 8) }
    private val composer = ComposerPanel(project, onSend = { send(null) }, onStop = { service.stop() })
    private val reviewBanner = JPanel(BorderLayout()).apply {
        isVisible = false
        background = JBColor(0xFFF8E1, 0x3D3A2A)
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(4, 8))
    }

    private var streamingView: AssistantMessageView? = null
    private var pendingStreamText: String? = null
    private val toolOwners = HashMap<String, AssistantMessageView>()
    private val streamTimer = Timer(70) { flushStream() }.apply { isRepeats = false }

    init {
        Disposer.register(parent, this)
        add(createHeader(), BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(reviewBanner, BorderLayout.NORTH)
            add(composer, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)

        composer.modeCombo.addActionListener { composer.modeCombo.item?.let { service.setMode(it) } }
        composer.modelCombo.addActionListener {
            (composer.modelCombo.editor.item as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { service.setModel(it) }
        }
        service.addListener(this) { onEvent(it) }
        changes.addListener(this) { SwingUtilities.invokeLater { updateReviewBanner() } }

        renderConversation()
        loadModels()
        updateReviewBanner()
        composer.setRunning(service.isRunning)
    }

    // ------------------------------------------------------------------ Kopfzeile / Aktionen

    private fun createHeader(): JPanel {
        val group = DefaultActionGroup().apply {
            add(action("Neuer Chat", AllIcons.General.Add) { service.newChat() })
            add(action("Verlauf", AllIcons.Vcs.History) { showHistory() })
            add(action("Chat umbenennen", AllIcons.Actions.Edit) { renameChat() })
            add(action("Chat löschen", AllIcons.Actions.GC) { deleteChat() })
            addSeparator()
            add(action("Projektregeln neu laden", AllIcons.Actions.Refresh) { reloadRules() })
            add(action("Regeldatei öffnen/anlegen", AllIcons.Actions.MenuOpen) { RulesFile.openOrCreate(project) })
            add(action("Einstellungen", AllIcons.General.Settings) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "OO-Assistant")
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("OOAssistantChat", group, true)
        toolbar.targetComponent = this
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(titleLabel, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
    }

    private fun action(text: String, icon: javax.swing.Icon, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = !service.isRunning || text == "Einstellungen"
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private fun showHistory() {
        val items = service.history()
        if (items.isEmpty()) {
            Messages.showInfoMessage(project, "Noch keine gespeicherten Chats in diesem Projekt.", "OO-Assistant")
            return
        }
        val format = SimpleDateFormat("dd.MM.yyyy HH:mm")
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle("Chat-Verlauf")
            .setRenderer(textListCellRenderer<ConversationSummary> { value ->
                "${value.title}  ·  ${format.format(Date(value.updatedAt))}  ·  ${value.messageCount} Nachrichten"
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
        if (Messages.showYesNoDialog(project, "Chat „${conv.title}“ löschen?", "OO-Assistant", null) == Messages.YES) service.delete(conv.id)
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

    private fun send(override: String?) {
        if (service.isRunning) return
        val text = override ?: composer.input.text
        val attachments = service.pendingAttachments
        if (text.isBlank() && attachments.isEmpty()) return
        composer.modeCombo.item?.let { service.setMode(it) }
        (composer.modelCombo.editor.item as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { service.setModel(it) }
        val editorContext = if (composer.includeEditor.isSelected) editorContext() else null
        service.send(text, attachments, editorContext)
        if (override == null) composer.input.text = ""
        service.clearAttachments()
    }

    private fun implementPlan() {
        composer.modeCombo.item = ChatMode.CODE
        service.setMode(ChatMode.CODE)
        send(Prompts.IMPLEMENT_PLAN)
    }

    private fun editorContext(): EditorContext? {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        val file = editor.virtualFile ?: return null
        val sandbox = ProjectSandbox.get(project)
        if (!sandbox.isReadAllowed(file)) return null
        val caret = editor.caretModel.logicalPosition.line + 1
        val sel = editor.selectionModel
        return if (sel.hasSelection()) {
            EditorContext(sandbox.relativePath(file), caret,
                editor.document.getLineNumber(sel.selectionStart) + 1, editor.document.getLineNumber(sel.selectionEnd) + 1)
        } else EditorContext(sandbox.relativePath(file), caret)
    }

    // ------------------------------------------------------------------ Darstellung

    private fun renderConversation() {
        messages.removeAll()
        toolOwners.clear()
        streamingView = null
        val conv = service.current
        titleLabel.text = conv.title
        composer.modeCombo.item = conv.mode
        val model = conv.model.ifBlank { AssistantSettings.get().chatModel.orEmpty() }
        if (model.isNotBlank()) composer.modelCombo.editor.item = model
        if (conv.messages.isEmpty()) messages.add(welcomeView())
        synchronized(conv) { conv.messages.toList() }.forEach { render(it, live = false) }
        if (conv.compaction != null) {
            // Hinweis bleibt über NOTICE-Nachrichten sichtbar
        }
        messages.revalidate()
        messages.repaint()
        scrollToBottom(force = true)
    }

    private fun welcomeView(): JPanel = JPanel(StackLayout(JBUI.scale(4))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(20, 10)
        add(JBLabel("OO-Assistant").apply { font = JBFont.h3().asBold() })
        val connection = CredentialsStore.cachedOrNull()
        val hint = if (connection == null || !connection.isComplete)
            "Bitte zuerst LiteLLM-URL und API-Key unter Einstellungen › Tools › OO-Assistant eintragen."
        else "Ask: Fragen zum Code · Plan: Umsetzungsplan erstellen · Code: Änderungen umsetzen (mit Review)."
        add(WrappingHtmlPane().apply { setHtml(MarkdownHtml.plain(hint)) })
    }

    private fun render(msg: ChatMessage, live: Boolean) {
        when (msg.role) {
            Role.USER -> {
                if (messages.componentCount == 1 && messages.getComponent(0) !is UserMessageView && service.current.messages.size <= 2) {
                    messages.removeAll()
                }
                messages.add(UserMessageView(msg.display ?: msg.content.orEmpty(), msg.attachments.filter { !it.hidden }.map { it.label }, msg.mode))
            }
            Role.ASSISTANT -> {
                val view = streamingView ?: AssistantMessageView(project) { implementPlan() }.also { messages.add(it) }
                streamingView = null
                pendingStreamText = null
                view.finish(msg)
                for (call in msg.toolCalls) {
                    view.addToolCall(call, describe(call))
                    toolOwners[call.id] = view
                }
                if (msg.content.isNullOrBlank() && msg.toolCalls.isEmpty()) messages.remove(view)
            }
            Role.TOOL -> {
                val card = msg.toolCallId?.let { toolOwners[it]?.toolView(it) }
                if (card != null && (!live || !card.hasResult)) card.setResult(ToolResult(msg.content.orEmpty(), msg.isError, null))
            }
            Role.NOTICE -> messages.add(NoticeView(msg.content.orEmpty(), msg.isError))
        }
        messages.revalidate()
    }

    private fun describe(call: ToolCall): String = try {
        val args = StreamAccumulator.json.parseToJsonElement(call.arguments).let { it as kotlinx.serialization.json.JsonObject }
        ToolRegistry.tools(project).firstOrNull { it.name == call.name }?.describeCall(args) ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun onEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.ConversationChanged -> renderConversation()
            is AgentEvent.MessageAdded -> {
                if (event.message.role == Role.ASSISTANT) flushStream()
                render(event.message, live = true)
                scrollToBottom()
            }
            AgentEvent.StreamStarted -> {
                val view = AssistantMessageView(project) { implementPlan() }
                streamingView = view
                messages.add(view)
                messages.revalidate()
                scrollToBottom()
            }
            is AgentEvent.StreamDelta -> {
                pendingStreamText = event.fullText
                if (!streamTimer.isRunning) streamTimer.start()
            }
            is AgentEvent.ToolStarted -> {}
            is AgentEvent.ToolFinished -> {
                toolOwners[event.call.id]?.toolView(event.call.id)?.setResult(event.result)
                scrollToBottom()
            }
            is AgentEvent.RunStateChanged -> {
                composer.setRunning(event.running)
                if (!event.running) {
                    flushStream()
                    streamingView?.let { if (pendingStreamText.isNullOrBlank()) messages.remove(it) }
                    streamingView = null
                    composer.statusLabel.text = composer.statusLabel.text.takeIf { it.startsWith("Kontext") }
                    updateReviewBanner()
                    titleLabel.text = service.current.title
                } else {
                    composer.statusLabel.text = "Arbeitet…"
                }
            }
            is AgentEvent.UsageUpdated -> {
                val cache = if (event.last.promptTokens > 0) " · Cache ${(event.last.cacheHitRate * 100).toInt()}%" else ""
                composer.statusLabel.text = "Kontext ${event.contextTokens / 1000}k/${event.maxContextTokens / 1000}k$cache"
            }
            is AgentEvent.Status -> composer.statusLabel.text = event.text ?: ""
            AgentEvent.AttachmentsChanged -> composer.refreshChips()
        }
    }

    private fun flushStream() {
        val text = pendingStreamText ?: return
        val view = streamingView ?: return
        val atBottom = isAtBottom()
        view.setMarkdown(text)
        messages.revalidate()
        if (atBottom) scrollToBottom(force = true)
    }

    private fun isAtBottom(): Boolean {
        val bar = scroll.verticalScrollBar
        return bar.value + bar.visibleAmount >= bar.maximum - JBUI.scale(60)
    }

    private fun scrollToBottom(force: Boolean = false) {
        if (!force && !isAtBottom()) return
        SwingUtilities.invokeLater {
            messages.validate()
            val bar = scroll.verticalScrollBar
            bar.value = bar.maximum
        }
    }

    // ------------------------------------------------------------------ Review-Banner

    private fun updateReviewBanner() {
        uiScope.launch {
            val pending = changes.pendingChanges()
            reviewBanner.removeAll()
            if (pending.isEmpty() || service.isRunning) {
                reviewBanner.isVisible = false
                reviewBanner.parent?.revalidate()
                return@launch
            }
            val added = pending.sumOf { it.added }
            val removed = pending.sumOf { it.removed }
            reviewBanner.add(JBLabel("${pending.size} Datei(en) vom Agenten geändert  (+$added −$removed)", AllIcons.Actions.Diff, JBLabel.LEFT), BorderLayout.CENTER)
            reviewBanner.add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(JButton("Review").apply { addActionListener { openReview() } })
                add(JButton("Alle übernehmen", AllIcons.Actions.Checked).apply { addActionListener { uiScope.launch { changes.acceptAll() } } })
                add(JButton("Alle verwerfen", AllIcons.Actions.Rollback).apply {
                    addActionListener {
                        if (Messages.showYesNoDialog(project, "Alle ${pending.size} Änderungen des Agenten verwerfen?", "OO-Assistant", null) == Messages.YES) {
                            uiScope.launch { changes.rejectAll() }
                        }
                    }
                })
            }, BorderLayout.EAST)
            reviewBanner.isVisible = true
            reviewBanner.parent?.revalidate()
            reviewBanner.repaint()
        }
    }

    private fun openReview() {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ChatToolWindowFactory.ID) ?: return
        toolWindow.contentManager.findContent(ChatToolWindowFactory.REVIEW_TAB)?.let { toolWindow.contentManager.setSelectedContent(it) }
        toolWindow.show()
    }

    private fun loadModels() {
        uiScope.launch {
            try {
                val connection = withContext(Dispatchers.IO) { CredentialsStore.load() }
                if (!connection.isComplete) return@launch
                val models = withContext(Dispatchers.IO) { ModelCatalog.get().refresh() }
                val selected = composer.modelCombo.editor.item as? String
                composer.modelCombo.removeAllItems()
                models.forEach { composer.modelCombo.addItem(it) }
                val target = selected?.takeIf { it.isNotBlank() } ?: AssistantSettings.get().chatModel?.takeIf { it.isNotBlank() } ?: models.firstOrNull()
                if (target != null) {
                    composer.modelCombo.selectedItem = target
                    service.setModel(target)
                }
            } catch (e: Exception) {
                composer.statusLabel.text = "Modelle nicht ladbar"
                composer.statusLabel.toolTipText = e.message
            }
        }
    }

    override fun dispose() {
        streamTimer.stop()
        uiScope.cancel()
    }
}
