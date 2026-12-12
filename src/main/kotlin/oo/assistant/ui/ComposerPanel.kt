package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.ide.util.gotoByName.ChooseByNamePopup
import com.intellij.ide.util.gotoByName.ChooseByNamePopupComponent
import com.intellij.ide.util.gotoByName.GotoFileModel
import com.intellij.ide.util.gotoByName.GotoSymbolModel2
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileSystemItem
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.PendingQuestion
import oo.assistant.chat.QuestionResponse
import oo.assistant.llm.ReasoningEffort
import oo.assistant.sandbox.ProjectSandbox
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.Transferable
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.TransferHandler

/**
 * Eingabebereich: Karte mit Anhängen, Text, Plus-Menü und Senden; darunter Modus, Modell, Reasoning und Status.
 * Die aktive Editor-Datei wird automatisch als Kontext mitgesendet (als Chip sichtbar, wegklickbar).
 */
class ComposerPanel(
    private val project: Project,
    private val onSend: () -> Unit,
    private val onStop: () -> Unit,
    private val onModeChanged: (ChatMode) -> Unit,
    private val onModelChanged: (String) -> Unit,
    private val onReasoningChanged: (ReasoningEffort) -> Unit,
    /** Esc im Eingabefeld (außerhalb einer Rückfrage), z. B. um das Bearbeiten einer Nachricht abzubrechen. */
    private val onEscape: () -> Boolean = { false },
) : JPanel(BorderLayout(0, JBUI.scale(4))) {

    private val service = ChatService.get(project)
    private val sandbox = ProjectSandbox.get(project)

    val input = JBTextArea(2, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        emptyText.text = PLACEHOLDER
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H, 2, ChatTheme.PAD_H)
    }

    private var models: List<String> = emptyList()

    private val modeSelector = SelectorButton(
        initial = ChatMode.ASK,
        placeholder = "Modus",
        items = { ChatMode.entries.toList() },
        label = { it.label },
        description = { modeDescription(it) },
        onSelect = { onModeChanged(it) },
    ).apply { toolTipText = "Modus" }

    private val modelSelector = SelectorButton<String>(
        initial = null,
        placeholder = "Modell wählen",
        items = { models.ifEmpty { listOfNotNull(model) } },
        emptyText = "Keine Modelle geladen – LiteLLM-Verbindung in den Einstellungen prüfen.",
        onSelect = { onModelChanged(it) },
    ).apply { toolTipText = "Chat-Modell (über LiteLLM)" }

    /** Vom gewählten Modell unterstützte Reasoning-Stufen („Standard“ ist immer dabei). */
    private var reasoningLevels: List<ReasoningEffort> = listOf(ReasoningEffort.DEFAULT)

    private val reasoningSelector = SelectorButton(
        initial = ReasoningEffort.DEFAULT,
        placeholder = ReasoningEffort.DEFAULT.label,
        items = { reasoningLevels },
        label = { it.label },
        description = { it.description },
        onSelect = { onReasoningChanged(it) },
    )

    /** Status- und Fehlertexte (teils vom Server/Agenten) – nie als HTML interpretieren. */
    val statusLabel = plainLabel()
    /** Budget des API-Keys (rechts in der Optionsleiste). */
    val quota = QuotaButton()
    private val chips = JPanel(WrapLayout(JBUI.scale(4), JBUI.scale(4))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H - 2, 0, ChatTheme.PAD_H - 2)
    }
    private val attachButton = FlatButton(icon = AllIcons.General.Add, tooltip = "Kontext hinzufügen (@)", surface = 1) { showAttachMenu() }
    private val sendButton = FlatButton("Senden", AllIcons.Actions.Execute, "Senden (Enter)", surface = 1) { primaryAction() }
    /** Nur während einer Rückfrage sichtbar (der Senden-Button beantwortet dann die Frage). */
    private val stopButton = FlatButton(icon = AllIcons.Actions.Suspend, tooltip = "Lauf abbrechen", surface = 1) { onStop() }.apply { isVisible = false }
    private val card = RoundedPanel(BorderLayout(), ChatTheme.RADIUS + 2, ChatTheme.cardBackground, ChatTheme.cardBorder)
    private val questionHolder = JPanel(BorderLayout()).apply { isOpaque = false; isVisible = false }
    private var running = false

    /** Offene Rückfrage des Agenten; das Textfeld ist dann die eigene Antwort. */
    private var question: QuestionPanel? = null
    /** Vor der Rückfrage eingegebener Text, wird danach wiederhergestellt. */
    private var draft: String? = null

    /** Aktuell im Editor aktive Datei (wird automatisch mitgesendet, sofern nicht weggeklickt). */
    private var activeFile: VirtualFile? = null
    private var dismissedActiveFile: VirtualFile? = null

    val includeActiveFile: Boolean
        get() = activeFile != null && dismissedActiveFile != activeFile

    var mode: ChatMode
        get() = modeSelector.selected ?: ChatMode.ASK
        set(value) {
            modeSelector.selected = value
        }

    var model: String?
        get() = modelSelector.selected
        set(value) {
            modelSelector.selected = value?.takeIf { it.isNotBlank() }
        }

    var reasoningEffort: ReasoningEffort
        get() = reasoningSelector.selected ?: ReasoningEffort.DEFAULT
        set(value) {
            reasoningSelector.selected = value
        }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.OUTER, ChatTheme.PAD_V, ChatTheme.OUTER)

        val scroll = object : JBScrollPane(input) {
            /** Wächst mit dem Inhalt von MIN_LINES bis MAX_LINES Zeilen, danach wird gescrollt. */
            override fun getPreferredSize(): Dimension {
                val line = input.getFontMetrics(input.font).height
                val extra = input.insets.top + input.insets.bottom
                val h = input.preferredSize.height.coerceIn(line * MIN_LINES + extra, line * MAX_LINES + extra)
                return Dimension(super.getPreferredSize().width, h)
            }
        }.apply {
            border = JBUI.Borders.empty()
            isOpaque = false
            viewport.isOpaque = false
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        // Gleicher Abstand links und rechts: Plus-Button und Senden-Button sitzen gleich weit vom Rand
        val bar = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, BAR_INSET, BAR_INSET, BAR_INSET)
            add(attachButton, BorderLayout.WEST)
            add(JPanel(com.intellij.ui.components.panels.HorizontalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(stopButton)
                add(sendButton)
            }, BorderLayout.EAST)
        }
        card.add(JPanel(StackLayout(0)).apply {
            isOpaque = false
            add(questionHolder)
            add(chips)
        }, BorderLayout.NORTH)
        card.add(scroll, BorderLayout.CENTER)
        card.add(bar, BorderLayout.SOUTH)

        // Unter der Karte: Modus + Modell + Reasoning links (Text bündig mit dem Eingabetext), Status und Budget rechts.
        // Die Auswahl-Buttons liegen in der Mitte und werden bei schmalem Fenster ausgeblendet abgeschnitten;
        // das Budget-Icon bleibt immer am rechten Rand stehen.
        val options = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, ChatTheme.PAD_H - 4, 0, BAR_INSET - 4)
            add(FadingRow(JBUI.scale(2)).apply {
                add(modeSelector)
                add(modelSelector)
                add(reasoningSelector)
            }, BorderLayout.CENTER)
            add(JPanel(com.intellij.ui.components.panels.HorizontalLayout(JBUI.scale(4), javax.swing.SwingConstants.CENTER)).apply {
                isOpaque = false
                add(statusLabel)
                add(quota)
            }, BorderLayout.EAST)
        }
        add(card, BorderLayout.CENTER)
        add(options, BorderLayout.SOUTH)
        applyFonts()
        updateReasoningSelector()

        input.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) { card.line = ChatTheme.focusBorder; card.repaint() }
            override fun focusLost(e: FocusEvent) { card.line = ChatTheme.cardBorder; card.repaint() }
        })
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown && !e.isControlDown) {
                    e.consume()
                    if (question != null || !running) primaryAction()
                } else if (e.keyCode == KeyEvent.VK_ESCAPE && question == null && onEscape()) {
                    e.consume()
                }
            }

            override fun keyTyped(e: KeyEvent) {
                val q = question
                if (q != null) {
                    // Ziffer im leeren Feld wählt eine Option der Rückfrage
                    if (q.handleDigit(e.keyChar)) e.consume()
                    return
                }
                if (e.keyChar == '@') {
                    val pos = input.caretPosition
                    val before = if (pos > 0) input.text[pos - 1] else ' '
                    if (before.isWhitespace()) {
                        e.consume()
                        showAttachMenu()
                    }
                }
            }
        })
        input.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) {
                updateSendButton()
                card.revalidate()
            }
        })
        val dropHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport): Boolean = FileCopyPasteUtil.isFileListFlavorAvailable(support.dataFlavors)
            override fun importData(support: TransferSupport): Boolean = importFiles(support.transferable)
        }
        input.transferHandler = DelegatingTextTransferHandler(input.transferHandler, dropHandler)
        transferHandler = dropHandler
        refreshChips()
    }

    /** Verfolgt die aktive Editor-Datei, solange [parent] lebt. */
    fun trackActiveFile(parent: Disposable) {
        project.messageBus.connect(parent).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = updateActiveFile()
        })
        updateActiveFile()
    }

    private fun updateActiveFile() {
        val file = FileEditorManager.getInstance(project).selectedEditor?.file
            ?.takeIf { it.isValid && !it.isDirectory && it.isInLocalFileSystem && sandbox.isReadAllowed(it) && FileDocumentManager.getInstance().getDocument(it) != null }
        if (file != activeFile) {
            activeFile = file
            dismissedActiveFile = null
            refreshChips()
        }
    }

    /** Schriften nach Änderung der Einstellungen neu setzen. */
    fun applyFonts() {
        input.font = ChatTheme.font()
        for (c in listOf(modeSelector, modelSelector, reasoningSelector, sendButton, statusLabel)) c.font = ChatTheme.smallFont()
        question?.applyFonts()
        modeSelector.foreground = ChatTheme.foreground
        modelSelector.foreground = ChatTheme.foreground
        reasoningSelector.foreground = ChatTheme.foreground
        sendButton.foreground = ChatTheme.foreground
        statusLabel.foreground = ChatTheme.muted
        refreshChips()
        revalidate()
        repaint()
    }

    fun setModels(list: List<String>) {
        models = list
    }

    /** Setzt die vom aktuellen Modell unterstützten Stufen; nur „Standard“ → Auswahl deaktiviert. */
    fun setReasoningLevels(levels: List<ReasoningEffort>) {
        reasoningLevels = levels.ifEmpty { listOf(ReasoningEffort.DEFAULT) }
        updateReasoningSelector()
    }

    private fun updateReasoningSelector() {
        val selectable = reasoningLevels.size > 1
        reasoningSelector.isEnabled = !running && selectable
        reasoningSelector.toolTipText = if (selectable) "Reasoning-Aufwand" else "Reasoning-Aufwand – das gewählte Modell bietet keine einstellbaren Stufen"
    }

    fun setRunning(value: Boolean) {
        running = value
        modeSelector.isEnabled = !value
        modelSelector.isEnabled = !value
        updateReasoningSelector()
        updateSendButton()
    }

    /** Senden-Button: „Senden“, „Stopp“ während eines Laufs, „Weiter“/„Antworten“ während einer Rückfrage. */
    private fun updateSendButton() {
        val q = question
        when {
            q != null -> {
                sendButton.text = q.primaryLabel
                sendButton.icon = AllIcons.Actions.Execute
                sendButton.toolTipText = if (q.isLast) "Antworten senden (Enter)" else "Nächste Frage (Enter)"
                sendButton.isEnabled = q.canProceed()
            }
            running -> {
                sendButton.text = "Stopp"
                sendButton.icon = AllIcons.Actions.Suspend
                sendButton.toolTipText = "Lauf abbrechen"
                sendButton.isEnabled = true
            }
            else -> {
                sendButton.text = "Senden"
                sendButton.icon = AllIcons.Actions.Execute
                sendButton.toolTipText = "Senden (Enter)"
                sendButton.isEnabled = true
            }
        }
        stopButton.isVisible = q != null
    }

    private fun primaryAction() {
        val q = question
        when {
            q != null -> if (!q.proceed()) statusLabel.text = "Option wählen oder eigene Antwort eingeben"
            running -> onStop()
            else -> onSend()
        }
    }

    /** Zeigt eine Rückfrage des Agenten oberhalb des Textfelds. */
    fun showQuestion(pending: PendingQuestion, onAnswer: (QuestionResponse) -> Unit) {
        if (question?.pending?.id == pending.id) return
        if (question == null) draft = input.text
        input.text = ""
        val panel = QuestionPanel(pending, input, onChanged = { updateSendButton() }, onAnswer = { response ->
            input.text = ""
            onAnswer(response)
        })
        question = panel
        questionHolder.removeAll()
        questionHolder.add(panel, BorderLayout.CENTER)
        questionHolder.isVisible = true
        input.emptyText.text = QUESTION_PLACEHOLDER
        attachButton.isVisible = false
        chips.isVisible = false
        updateSendButton()
        revalidate()
        repaint()
        input.requestFocusInWindow()
    }

    /** Entfernt die Rückfrage (beantwortet, übersprungen oder Lauf abgebrochen). */
    fun hideQuestion(id: String? = null) {
        val q = question ?: return
        if (id != null && q.pending.id != id) return
        question = null
        questionHolder.removeAll()
        questionHolder.isVisible = false
        input.emptyText.text = PLACEHOLDER
        input.text = draft.orEmpty()
        draft = null
        attachButton.isVisible = true
        updateSendButton()
        refreshChips()
        revalidate()
        repaint()
    }

    fun refreshChips() {
        chips.removeAll()
        val pending = service.pendingAttachments
        val active = activeFile
        if (active != null && includeActiveFile) {
            val rel = sandbox.relativePath(active)
            if (pending.none { it.path == rel && it.startLine == null }) {
                chips.add(FileChip(project, rel, active.name, false, surfaceLevel = 1, suffix = "aktiv",
                    tooltip = "Aktive Datei – wird automatisch mitgesendet (Pfad, Cursor, Auswahl)",
                    onRemove = { dismissedActiveFile = active; refreshChips() }))
            }
        }
        for (ref in pending) {
            chips.add(FileChip(project, ref.path, ref.label, ref.isDirectory, surfaceLevel = 1, onRemove = { service.removeAttachment(ref) },
                icon = if (ref.path == "." || ref.path.isEmpty()) AllIcons.Actions.ProjectDirectory else null))
        }
        chips.isVisible = chips.componentCount > 0 && question == null
        chips.revalidate()
        card.revalidate()
        card.repaint()
    }

    fun addFile(file: VirtualFile) {
        if (!sandbox.isReadAllowed(file)) {
            statusLabel.text = "Gesperrt: ${file.name}"
            return
        }
        service.addAttachment(AttachmentRef(sandbox.relativePath(file), isDirectory = file.isDirectory))
    }

    private fun showAttachMenu() {
        AttachMenu(
            project,
            onAttach = { ref -> service.addAttachment(ref); input.requestFocusInWindow() },
            onChooseFile = { chooseFile() },
            onChooseSymbol = { chooseSymbol() },
        ).show(attachButton)
    }

    private fun importFiles(t: Transferable): Boolean {
        val files = FileCopyPasteUtil.getFileList(t) ?: return false
        val lfs = LocalFileSystem.getInstance()
        files.mapNotNull { lfs.refreshAndFindFileByIoFile(it) }.forEach { addFile(it) }
        return true
    }

    private fun chooseFile() {
        val popup = ChooseByNamePopup.createPopup(project, GotoFileModel(project), null as PsiElement?)
        popup.invoke(object : ChooseByNamePopupComponent.Callback() {
            override fun elementChosen(element: Any?) {
                val vf = when (element) {
                    is PsiFileSystemItem -> element.virtualFile
                    is VirtualFile -> element
                    else -> null
                } ?: return
                addFile(vf)
                input.requestFocusInWindow()
            }
        }, ModalityState.current(), false)
    }

    /** Symbol suchen und als Zeilenbereich der Datei anhängen. */
    private fun chooseSymbol() {
        val disposable = Disposer.newDisposable("OO-Assistant symbol chooser")
        val popup = ChooseByNamePopup.createPopup(project, GotoSymbolModel2(project, disposable), null as PsiElement?)
        popup.invoke(object : ChooseByNamePopupComponent.Callback() {
            override fun elementChosen(element: Any?) {
                val psi = element as? PsiElement ?: return
                val ref = runReadActionBlocking {
                    val file = psi.containingFile?.virtualFile ?: return@runReadActionBlocking null
                    if (!sandbox.isReadAllowed(file)) return@runReadActionBlocking null
                    val doc = FileDocumentManager.getInstance().getDocument(file) ?: return@runReadActionBlocking null
                    val range = psi.textRange ?: return@runReadActionBlocking null
                    AttachmentRef(sandbox.relativePath(file), doc.getLineNumber(range.startOffset) + 1, doc.getLineNumber(range.endOffset) + 1)
                }
                if (ref != null) service.addAttachment(ref) else statusLabel.text = "Symbol nicht anhängbar"
                input.requestFocusInWindow()
            }

            override fun onClose() {
                Disposer.dispose(disposable)
            }
        }, ModalityState.current(), false)
    }

    private fun modeDescription(mode: ChatMode): String = when (mode) {
        ChatMode.ASK -> "Fragen zum Code, nur lesend"
        ChatMode.PLAN -> "Umsetzungsplan erstellen, nur lesend"
        ChatMode.CODE -> "Änderungen umsetzen, mit Review"
    }

    companion object {
        private const val MIN_LINES = 2
        private const val MAX_LINES = 10
        private const val BAR_INSET = 8
        private const val PLACEHOLDER = "Nachricht an OO-Assistant…  (@ fügt Kontext hinzu)"
        private const val QUESTION_PLACEHOLDER = "Eigene Antwort eingeben – oder leer lassen für die gewählte Option"
    }
}

/** Textfeld behält Copy/Paste, Dateien werden an den Drop-Handler weitergereicht. */
private class DelegatingTextTransferHandler(private val text: TransferHandler?, private val files: TransferHandler) : TransferHandler() {
    override fun canImport(support: TransferSupport): Boolean = files.canImport(support) || (text?.canImport(support) ?: false)
    override fun importData(support: TransferSupport): Boolean =
        if (files.canImport(support)) files.importData(support) else text?.importData(support) ?: false
    override fun getSourceActions(c: JComponent?): Int = text?.getSourceActions(c) ?: NONE
    override fun exportToClipboard(comp: JComponent?, clip: java.awt.datatransfer.Clipboard?, action: Int) {
        text?.exportToClipboard(comp, clip, action)
    }
}

/**
 * Horizontale Zeile, die bei Platzmangel rechts abgeschnitten wird; der Übergang wird
 * mit einem Verlauf in die Hintergrundfarbe ausgeblendet.
 */
private class FadingRow(gap: Int) : JPanel(com.intellij.ui.components.panels.HorizontalLayout(gap)) {
    init {
        isOpaque = false
    }

    override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)

    override fun paintChildren(g: java.awt.Graphics) {
        super.paintChildren(g)
        if (preferredSize.width <= width || width <= 0) return
        val fade = minOf(JBUI.scale(FADE), width)
        val g2 = g.create() as java.awt.Graphics2D
        try {
            val bg = ChatTheme.background
            val transparent = java.awt.Color(bg.red, bg.green, bg.blue, 0)
            g2.paint = java.awt.GradientPaint((width - fade).toFloat(), 0f, transparent, width.toFloat(), 0f, bg)
            g2.fillRect(width - fade, 0, fade, height)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val FADE = 28
    }
}
