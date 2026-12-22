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
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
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
import oo.assistant.chat.ImageStore
import oo.assistant.chat.PendingQuestion
import oo.assistant.chat.QuestionResponse
import oo.assistant.llm.ReasoningEffort
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.sandbox.toNioPathOrNull
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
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
 * Ebenso Markierungen: je Datei die aktuelle Auswahl im Editor sowie eine Markierung im Chat – jeweils als
 * eigener Chip, bis sie aufgehoben, weggeklickt oder mit einer Nachricht gesendet wurde.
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
    /** `/` am Anfang des leeren Eingabefelds: Befehlsliste anzeigen. */
    private val onSlash: () -> Unit = {},
) : JPanel(BorderLayout(0, JBUI.scale(4))) {

    /** Für das Plus-Menü: Regeln, die nur bei Bedarf gelten (von [ChatPanel] im Hintergrund geladen). */
    var optionalRules: List<oo.assistant.agent.ScopedRule> = emptyList()

    /** Für das Plus-Menü: „Lokale Änderungen“ anbieten (VCS-Modul aktiv). */
    var localChangesAvailable: Boolean = false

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
        trailingIcon = { CostIcon.of(costTier(it)) },
        itemTooltip = { costTooltip(it) },
        onSelect = { onModelChanged(it) },
    ).apply { toolTipText = "Chat-Modell (über LiteLLM)" }

    private fun costTier(model: String): oo.assistant.llm.CostTier? {
        val s = oo.assistant.settings.AssistantSettings.get()
        val costs = oo.assistant.llm.ModelCosts
        return costs.tier(model, oo.assistant.llm.ModelCatalog.get().info(model), costs.threshold(s.costMediumFrom), costs.threshold(s.costHighFrom))
    }

    private fun costTooltip(model: String): String {
        val info = oo.assistant.llm.ModelCatalog.get().info(model)
        val tier = costTier(model)
        val input = oo.assistant.llm.ModelCosts.inputPerMillion(info)
        val output = info?.outputCostPerToken?.takeIf { it > 0 }?.let { it * 1_000_000 }
        val prices = listOfNotNull(input?.let { "Eingabe " + usd(it) }, output?.let { "Ausgabe " + usd(it) })
        return when {
            prices.isNotEmpty() -> "Preisklasse ${tier?.label ?: "unbekannt"} – " + prices.joinToString(", ") + " pro 1 Mio. Tokens"
            tier != null -> "Preisklasse ${tier.label} (geschätzt nach Modellfamilie, LiteLLM liefert keinen Preis)"
            else -> "Kosten unbekannt (LiteLLM liefert keinen Preis)"
        }
    }

    private fun usd(value: Double): String = "$" + String.format(java.util.Locale.GERMANY, "%.2f", value).removeSuffix(",00")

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
    private val sendButton = FlatButton("Senden", AllIcons.Actions.Execute, "Senden (Enter) – neue Zeile mit Shift+Enter", surface = 1) { primaryAction() }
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

    /** Aktuelle Markierung je Datei (relativer Pfad), zuletzt geänderte zuletzt. */
    private val editorSelections = LinkedHashMap<String, AttachmentRef>()
    /** Markierung im Chat (höchstens eine; gesetzt von [ChatPanel]). */
    private var chatSelection: AttachmentRef? = null
    /** Weggeklickte bzw. bereits gesendete Markierungen – erscheinen erst nach einer neuen Auswahl wieder. */
    private val dismissedSelections = HashSet<AttachmentRef>()
    /** Markierungen ändern sich beim Ziehen laufend – Chips gesammelt neu aufbauen. */
    private val selectionRefresh = javax.swing.Timer(SELECTION_DELAY_MS) { refreshChips() }.apply { isRepeats = false }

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

        // Wie im Editor: Shift+Enter, Umklammern der Markierung, Rückgängig, Zeile duplizieren/löschen
        ChatInputEditing.install(input)
        input.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) { card.line = ChatTheme.focusBorder; card.repaint() }
            override fun focusLost(e: FocusEvent) { card.line = ChatTheme.cardBorder; card.repaint() }
        })
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown && !e.isControlDown) {
                    e.consume()
                    if (question != null || !running) primaryAction()
                } else if (e.keyCode == KeyEvent.VK_ENTER && e.isShiftDown && !e.isControlDown && !e.isAltDown) {
                    // Normalerweise schon von der Aktion aus ChatInputEditing behandelt – Rückfall ohne Action-System
                    e.consume()
                    ChatInputEditing.insertNewline(input)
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
                if (e.keyChar == '/' && input.document.length == 0) {
                    // Zeichen normal einfügen lassen, danach die Befehlsliste öffnen
                    javax.swing.SwingUtilities.invokeLater { if (input.text == "/") onSlash() }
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
            // Bilder nur, wenn kein Text dabei ist (z. B. aus Office-Programmen kopiert: dann den Text einfügen)
            override fun canImport(support: TransferSupport): Boolean =
                FileCopyPasteUtil.isFileListFlavorAvailable(support.dataFlavors) ||
                    (support.isDataFlavorSupported(DataFlavor.imageFlavor) && !support.isDataFlavorSupported(DataFlavor.stringFlavor))

            override fun importData(support: TransferSupport): Boolean =
                if (FileCopyPasteUtil.isFileListFlavorAvailable(support.dataFlavors)) importFiles(support.transferable)
                else ImageClipboard.image(support.transferable)?.let { attachImage(it); true } ?: false
        }
        input.transferHandler = DelegatingTextTransferHandler(input.transferHandler, dropHandler)
        transferHandler = dropHandler
        refreshChips()
    }

    /** Verfolgt die aktive Editor-Datei und die Markierungen in Editoren, solange [parent] lebt. */
    fun trackActiveFile(parent: Disposable) {
        project.messageBus.connect(parent).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = updateActiveFile()
        })
        val factory = EditorFactory.getInstance()
        factory.eventMulticaster.addSelectionListener(object : SelectionListener {
            override fun selectionChanged(e: SelectionEvent) = updateEditorSelection(e.editor)
        }, parent)
        factory.addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorReleased(event: EditorFactoryEvent) {
                val rel = fileOf(event.editor)?.let { sandbox.relativePath(it) } ?: return
                // Andere Editoren derselben Datei (geteilte Ansicht) behalten ihre Markierung
                val other = factory.getEditors(event.editor.document, project).firstOrNull { it !== event.editor && it.selectionModel.hasSelection() }
                if (other != null) updateEditorSelection(other) else if (editorSelections.remove(rel) != null) scheduleSelectionRefresh()
            }
        }, parent)
        Disposer.register(parent) { selectionRefresh.stop() }
        factory.allEditors.filter { it.selectionModel.hasSelection() }.forEach { updateEditorSelection(it) }
        updateActiveFile()
    }

    /** Datei eines Haupteditors dieses Projekts, sofern lesbar – sonst `null` (Konsolen, Diffs, Code-Blöcke im Chat …). */
    private fun fileOf(editor: Editor): VirtualFile? {
        if (editor.project != project || editor.editorKind != EditorKind.MAIN_EDITOR) return null
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
        return file.takeIf { it.isValid && it.isInLocalFileSystem && !it.isDirectory && sandbox.isReadAllowed(it) }
    }

    private fun updateEditorSelection(editor: Editor) {
        val file = fileOf(editor) ?: return
        val rel = sandbox.relativePath(file)
        val ref = selectionRef(editor, rel)
        val previous = editorSelections[rel]
        if (ref == previous) return
        editorSelections.remove(rel)
        if (ref != null) editorSelections[rel] = ref
        // Neue Auswahl in der Datei: frühere „weggeklickt“-Markierungen dieser Datei vergessen
        dismissedSelections.removeIf { it.chat == null && it.path == rel && it != ref }
        scheduleSelectionRefresh()
    }

    private fun scheduleSelectionRefresh() {
        selectionRefresh.restart()
    }

    /**
     * Setzt die Markierung im Chat (`null` = aufgehoben). Eine neue Markierung ersetzt die vorige;
     * „weggeklickt“ gilt nur für genau diese Markierung.
     */
    fun setChatSelection(ref: AttachmentRef?) {
        if (ref == chatSelection) return
        chatSelection = ref
        dismissedSelections.removeIf { it.chat != null && it != ref }
        scheduleSelectionRefresh()
    }

    /** Markierungen, die mit der nächsten Nachricht gesendet werden (ohne bereits angehängte Bereiche). */
    fun selectionAttachments(): List<AttachmentRef> {
        val pending = service.pendingAttachments
        return (editorSelections.values.toList() + listOfNotNull(chatSelection))
            .filter { it !in dismissedSelections && pending.none { p -> p.sameTarget(it) } }
    }

    /** Nach dem Senden: die gesendeten Markierungen nicht erneut anbieten, bis sich die Auswahl ändert. */
    fun consumeSelections(sent: List<AttachmentRef>) {
        dismissedSelections += sent
        refreshChips()
    }

    /** Anker für Popups über dem Eingabefeld (z. B. Befehlsliste). */
    val popupAnchor: JComponent get() = card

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
                sendButton.toolTipText = "Senden (Enter) – neue Zeile mit Shift+Enter"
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
        // Rückgängig soll den Entwurf nicht in die Antwort auf die Rückfrage holen
        com.intellij.util.ui.SwingUndoUtil.resetUndoRedoActions(input)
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
        com.intellij.util.ui.SwingUndoUtil.resetUndoRedoActions(input)
        attachButton.isVisible = true
        updateSendButton()
        refreshChips()
        revalidate()
        repaint()
    }

    fun refreshChips() {
        selectionRefresh.stop()
        chips.removeAll()
        val pending = service.pendingAttachments
        val active = activeFile
        if (active != null && includeActiveFile) {
            val rel = sandbox.relativePath(active)
            if (pending.none { it.path == rel && it.startLine == null }) {
                chips.add(FileChip(project, rel, active.name, false, surfaceLevel = 1, suffix = "aktiv",
                    tooltip = "Aktive Datei – wird automatisch mitgesendet (Pfad und Cursor)",
                    onRemove = { dismissedActiveFile = active; refreshChips() }))
            }
        }
        for (ref in selectionAttachments()) {
            chips.add(attachmentChip(project, ref, surfaceLevel = 1,
                onClick = if (ref.chat == null) ({ FileLinks.open(project, "${ref.path}:${ref.startLine}") }) else null,
                onRemove = { dismissedSelections += ref; refreshChips() }))
        }
        for (ref in pending) {
            chips.add(attachmentChip(project, ref, surfaceLevel = 1, onRemove = { service.removeAttachment(ref) }))
        }
        chips.isVisible = chips.componentCount > 0 && question == null
        chips.revalidate()
        card.revalidate()
        card.repaint()
    }

    fun addFile(file: VirtualFile) {
        if (!file.isDirectory && ImageStore.isImageFile(file.name)) {
            attachImageFile(file)
            return
        }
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
            rules = optionalRules,
            localChangesAvailable = localChangesAvailable,
            onPasteImage = { ImageClipboard.image()?.let { attachImage(it) }; input.requestFocusInWindow() },
            onChooseImage = { chooseImageFile() },
        ).show(attachButton)
    }

    /** Bild aus Zwischenablage bzw. Drag & Drop: im Hintergrund verkleinern und speichern, dann als Chip anzeigen. */
    fun attachImage(image: java.awt.Image) {
        statusLabel.text = "Bild wird vorbereitet…"
        service.attachImage({ ImageStore.store(project, image, "Zwischenablage") }) { statusLabel.text = it.orEmpty() }
    }

    /**
     * Bilddatei anhängen. Dateien im Projekt unterliegen der Deny-Liste; Dateien außerhalb hat der Nutzer selbst
     * gewählt (wie beim Einfügen aus der Zwischenablage).
     */
    private fun attachImageFile(file: VirtualFile) {
        val nio = file.toNioPathOrNull()
        if (nio == null) {
            statusLabel.text = "Bild nicht lesbar: ${file.name}"
            return
        }
        if (sandbox.policy().isInsideRoot(nio) && !sandbox.isReadAllowed(file)) {
            statusLabel.text = "Gesperrt: ${file.name}"
            return
        }
        statusLabel.text = "Bild wird vorbereitet…"
        service.attachImage({ ImageStore.storeFile(project, nio) }) { statusLabel.text = it.orEmpty() }
    }

    private fun chooseImageFile() {
        val descriptor = FileChooserDescriptorFactory.singleFile()
            .withTitle("Bild anhängen")
            .withExtensionFilter("Bilder", *ImageStore.IMAGE_EXTENSIONS.toTypedArray())
        FileChooser.chooseFile(descriptor, project, null) { attachImageFile(it) }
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
        val disposable = Disposer.newDisposable("OO Assistant symbol chooser")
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
        ChatMode.ANALYZE -> "Gründliche Analyse mit Sub-Agenten, nur lesend"
        ChatMode.ORCHESTRATE -> "Sub-Agenten setzen um, Orchestrator prüft, mit Review"
    }

    companion object {
        private const val MIN_LINES = 2
        private const val MAX_LINES = 10
        private const val BAR_INSET = 8
        private const val SELECTION_DELAY_MS = 120
        private const val PLACEHOLDER = "Nachricht an OO Assistant…  (@ Kontext, / Befehle)"
        private const val QUESTION_PLACEHOLDER = "Eigene Antwort eingeben – oder leer lassen für die gewählte Option"
    }
}

/** Markierung des Editors als Zeilenbereich; endet sie am Zeilenanfang, zählt diese Zeile nicht mit. */
internal fun selectionRef(editor: Editor, rel: String): AttachmentRef? {
    val sel = editor.selectionModel
    if (!sel.hasSelection()) return null
    val doc = editor.document
    val start = sel.selectionStart
    val end = sel.selectionEnd
    if (end <= start) return null
    val from = doc.getLineNumber(start)
    var to = doc.getLineNumber(end)
    if (to > from && doc.getLineStartOffset(to) == end) to--
    return AttachmentRef(rel, from + 1, to + 1, selection = true)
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
        // Das Layout gibt jedem Eintrag genau seine bevorzugte Breite. Weicht sie ab, ist das Layout veraltet
        // (z. B. nach einem Lauf, in dem die Auswahl gesperrt war) und der Text würde mit „…“ gekürzt –
        // dann neu auslegen lassen, statt bis zum nächsten Resize falsch zu zeichnen.
        if (components.any { it.isVisible && it.width != it.preferredSize.width }) revalidate()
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
