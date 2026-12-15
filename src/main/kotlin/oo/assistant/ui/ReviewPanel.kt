package oo.assistant.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.impl.DiffRequestPanelImpl
import com.intellij.diff.impl.DiffSettingsHolder
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffTool
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.diff.util.Side
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import javax.swing.JList
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import oo.assistant.changes.ChangeKind
import oo.assistant.changes.ChangeTracker
import oo.assistant.changes.LineHunks
import oo.assistant.changes.PendingChange
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.DefaultListModel
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

/**
 * Review aller Agent-Änderungen: Dateiliste + Diff (Basis ↔ aktueller Stand), standardmäßig im Unified-Modus.
 * Annehmen/Verwerfen pro Datei, pro Abschnitt (Gutter-Schaltflächen bzw. Cursor im Diff) oder alles.
 *
 * Beide Seiten sind editierbar, damit der Diff-Viewer pro Abschnitt beide Richtungen anbietet – wie beim Mergen:
 * - links die **Basis** (Stand vor dem Agenten inkl. bereits übernommener Abschnitte) als In-Memory-Dokument.
 *   ✓ „Agent-Änderung übernehmen“ kopiert den Abschnitt in die Basis; der Tracker übernimmt sie sofort.
 * - rechts das **echte Dokument**. ↶ „Agent-Änderung verwerfen“ setzt den Abschnitt in der Datei zurück.
 *
 * Wird sowohl im Tool-Window-Tab als auch im großen [ReviewDialog] verwendet ([inDialog]).
 */
class ReviewPanel(
    private val project: Project,
    parent: Disposable,
    private val inDialog: Boolean = false,
    initialPath: String? = null,
    /** Im Dialog: vor „Datei öffnen“ den Dialog schließen, sonst bliebe der Editor dahinter blockiert. */
    private val beforeOpenFile: () -> Unit = {},
) : JPanel(BorderLayout()), Disposable {

    private val tracker = ChangeTracker.get(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val model = DefaultListModel<PendingChange>()
    private val list = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<PendingChange>() {
            override fun customizeCellRenderer(list: JList<out PendingChange>, value: PendingChange?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) return
                icon = when (value.kind) {
                    ChangeKind.ADDED -> AllIcons.General.Add
                    ChangeKind.DELETED -> AllIcons.General.Remove
                    ChangeKind.MODIFIED -> AllIcons.Actions.Edit
                }
                append(value.path)
                append("   +${value.added} −${value.removed}  (${value.kind.label})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (value.snapshot.authors.isNotEmpty()) {
                    append("  · Sub-Agent: " + value.snapshot.authors.joinToString(", "), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                }
            }
        }
        emptyText.text = "Keine offenen Agent-Änderungen"
    }
    private val diffPanel: DiffRequestPanel = createDiffPanel()
    private val summary = JBLabel().apply { border = JBUI.Borders.empty(0, 8) }
    private var preferredPath: String? = initialPath

    /** Aktuell angezeigter Diff; [baseline] ist die editierbare linke Seite (null bei gelöschten Dateien). */
    private class Shown(val path: String, val kind: ChangeKind, val baseline: Document?, val disposable: Disposable)
    private var shown: Shown? = null
    /** Unterdrückt Selektions-Events, während [refresh] die Liste neu befüllt. */
    private var refreshing = false
    private var trackerRefreshJob: Job? = null

    init {
        Disposer.register(parent, this)
        val group = DefaultActionGroup().apply {
            add(simple("Datei übernehmen", AllIcons.Actions.Checked) { selected()?.let { c -> launchAction { tracker.acceptFile(c.path) } } })
            add(simple("Datei verwerfen", AllIcons.Actions.Rollback) {
                selected()?.let { c ->
                    if (Messages.showYesNoDialog(this@ReviewPanel, "Änderungen an ${c.path} verwerfen?", "OO Assistant", null) == Messages.YES) {
                        launchAction { tracker.rejectFile(c.path) }
                    }
                }
            })
            addSeparator()
            add(simple("Alle übernehmen", AllIcons.Actions.CheckMulticaret) { launchAction { tracker.acceptAll() } })
            add(simple("Alle verwerfen", AllIcons.Actions.Cancel) {
                if (Messages.showYesNoDialog(this@ReviewPanel, "Alle Agent-Änderungen verwerfen?", "OO Assistant", null) == Messages.YES) {
                    launchAction { tracker.rejectAll() }
                }
            })
            addSeparator()
            add(simple("Datei öffnen", AllIcons.Actions.EditSource) {
                selected()?.let { c ->
                    beforeOpenFile()
                    FileLinks.open(project, c.path)
                }
            })
            add(simple("Aktualisieren", AllIcons.Actions.Refresh) { refresh() })
            if (!inDialog) add(simple("In großem Fenster öffnen", AllIcons.Actions.MoveToWindow) { openInDialog() })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("OOAssistantReview", group, true)
        toolbar.targetComponent = this
        val top = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(summary, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        val splitter = JBSplitter(true, if (inDialog) 0.2f else 0.25f).apply {
            firstComponent = JBScrollPane(list)
            secondComponent = diffPanel.component
        }
        add(top, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)

        list.addListSelectionListener { if (!it.valueIsAdjusting && !refreshing) showDiff(selected()) }
        tracker.addListener(this) { SwingUtilities.invokeLater { refresh() } }
        refresh()
    }

    fun refresh() {
        // Nur lesend – darf daher in jeder Modalität laufen (auch während der modale Dialog offen ist).
        uiScope.launch(ModalityState.any().asContextElement()) {
            val previous = preferredPath?.also { preferredPath = null } ?: selected()?.path
            val changes = tracker.pendingChanges()
            refreshing = true
            try {
                model.clear()
                changes.forEach { model.addElement(it) }
                summary.text = if (changes.isEmpty()) "Keine offenen Änderungen" else
                    "${changes.size} Datei(en)  +${changes.sumOf { it.added }} −${changes.sumOf { it.removed }}"
                val index = changes.indexOfFirst { it.path == previous }.takeIf { it >= 0 } ?: if (changes.isNotEmpty()) 0 else -1
                if (index >= 0) list.selectedIndex = index
            } finally {
                refreshing = false
            }
            // Bleibt die Datei ausgewählt und die Basis gleich, behält der Viewer Scroll-Position und Zustand.
            showDiff(selected())
        }
    }

    private fun selected(): PendingChange? = list.selectedValue

    fun selectedPath(): String? = selected()?.path

    /** Schreibende Aktionen laufen in der Modalität, in der sie ausgelöst wurden (Tool-Window bzw. Dialog). */
    private fun launchAction(block: suspend () -> Unit) {
        uiScope.launch(ModalityState.current().asContextElement()) { block() }
    }

    private fun openInDialog() {
        val dialog = ReviewDialog(project, selected()?.path)
        dialog.show()
        dialog.selectedPath?.let { path ->
            preferredPath = path
            refresh()
        }
    }

    private fun createDiffPanel(): DiffRequestPanel {
        applyUnifiedDefaultOnce()
        // Eigener „Ort“: eigene Viewer-Wahl (Unified/Side-by-side), ohne die globale Diff-Einstellung zu verändern.
        val context = UserDataHolderBase().apply { putUserData(DiffUserDataKeys.PLACE, DIFF_PLACE) }
        return DiffRequestPanelImpl(project, null, context).also { Disposer.register(this, it) }
    }

    private fun findDocument(path: String): Document? {
        val file = project.basePath?.let { LocalFileSystem.getInstance().findFileByNioFile(Path.of(it).resolve(path)) } ?: return null
        return FileDocumentManager.getInstance().getDocument(file)
    }

    private fun showDiff(change: PendingChange?) {
        val previous = shown
        val baselineText = change?.snapshot?.original?.let { StringUtil.convertLineSeparators(it) }.orEmpty()
        if (change != null && previous != null && previous.path == change.path && previous.kind == change.kind &&
            (previous.baseline == null || previous.baseline.text == baselineText)
        ) return // rechte Seite ist live, Basis unverändert → Viewer nicht neu aufbauen

        previous?.let { Disposer.dispose(it.disposable) }
        shown = null
        if (change == null) {
            diffPanel.setRequest(null)
            return
        }
        val disposable = Disposer.newDisposable(this, "OO Assistant Review-Diff")
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.path.substringAfterLast('/'))
        val file = project.basePath?.let { LocalFileSystem.getInstance().findFileByNioFile(Path.of(it).resolve(change.path)) }
        val currentDoc = file?.takeIf { change.kind != ChangeKind.DELETED }?.let { FileDocumentManager.getInstance().getDocument(it) }

        val left: DiffContent
        val right: DiffContent
        var baseline: Document? = null
        if (file == null || currentDoc == null) {
            // Gelöscht: nur das Original zeigen; verwerfen/übernehmen über die Datei-Aktionen.
            left = if (change.snapshot.existed) factory.create(project, baselineText, fileType) else factory.createEmpty()
            right = factory.createEmpty()
        } else {
            val doc = EditorFactory.getInstance().createDocument(baselineText)
            doc.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) = tracker.updateBaseline(change.path, doc.text)
            }, disposable)
            // Änderungen an der echten Datei (↶, Strg+Z, Tippen) → Dateiliste/Zähler nachziehen
            currentDoc.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) = scheduleTrackerRefresh()
            }, disposable)
            baseline = doc
            left = factory.create(project, doc, file)
            right = factory.create(project, file)
        }
        val leftTitle = if (change.snapshot.existed) "Basis (vor dem Agenten + übernommen)" else "Basis (neue Datei)"
        val request = SimpleDiffRequest(change.path, left, right, leftTitle, "Aktuell (Agent)")
        // Gutter-Schaltflächen: ✓ rechts→links = übernehmen, ↶ links→rechts = verwerfen
        request.putUserData(DiffUserDataKeysEx.VCS_DIFF_ACCEPT_RIGHT_ACTION_TEXT, "Agent-Änderung übernehmen")
        request.putUserData(DiffUserDataKeysEx.VCS_DIFF_ACCEPT_LEFT_ACTION_TEXT, "Agent-Änderung verwerfen")
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf<AnAction>(HunkAction(change.path, accept = true), HunkAction(change.path, accept = false)))
        shown = Shown(change.path, change.kind, baseline, disposable)
        diffPanel.setRequest(request)
    }

    private fun scheduleTrackerRefresh() {
        trackerRefreshJob?.cancel()
        trackerRefreshJob = uiScope.launch(ModalityState.any().asContextElement()) {
            delay(400)
            tracker.refreshAsync()
        }
    }

    /** Abschnitt am Cursor übernehmen/verwerfen – funktioniert im Unified- und im Side-by-side-Viewer. */
    private inner class HunkAction(private val path: String, private val accept: Boolean) : DumbAwareAction(
        if (accept) "Abschnitt übernehmen" else "Abschnitt verwerfen",
        "Änderungsabschnitt am Cursor ${if (accept) "übernehmen" else "auf die Basis zurücksetzen"}",
        if (accept) AllIcons.Actions.Checked else AllIcons.Diff.Revert,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = shown?.takeIf { it.path == path }?.baseline != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val baseline = shown?.takeIf { it.path == path }?.baseline ?: return
            val currentDoc = findDocument(path) ?: return
            val editor = e.getData(DiffDataKeys.CURRENT_EDITOR) ?: e.getData(CommonDataKeys.EDITOR) ?: return
            val caretLine = editor.caretModel.logicalPosition.line
            val viewer = e.getData(DiffDataKeys.DIFF_VIEWER)
            // Cursorzeile auf eine Seite abbilden; im Unified-Viewer liegen gelöschte Zeilen nur links.
            val (side, line) = when {
                viewer is UnifiedDiffViewer -> {
                    val right = viewer.transferLineFromOnesideStrict(Side.RIGHT, caretLine)
                    if (right >= 0) Side.RIGHT to right else Side.LEFT to viewer.transferLineFromOnesideStrict(Side.LEFT, caretLine)
                }
                editor.document == currentDoc -> Side.RIGHT to caretLine
                else -> Side.LEFT to caretLine
            }
            if (line < 0) return
            val original = baseline.text
            val current = currentDoc.text
            val hunk = tracker.hunks(original, current).firstOrNull { h ->
                if (side == Side.RIGHT) line in h.start2 until maxOf(h.end2, h.start2 + 1)
                else line in h.start1 until maxOf(h.end1, h.start1 + 1)
            } ?: return
            if (accept) {
                // In die Basis übernehmen – der Dokument-Listener aktualisiert den Tracker.
                val updated = LineHunks.replaceLines(original, hunk.start1, hunk.end1, current, hunk.start2, hunk.end2)
                WriteCommandAction.writeCommandAction(project).withName("OO Assistant: Abschnitt übernehmen")
                    .run<RuntimeException> { baseline.setText(updated) }
            } else {
                launchAction { tracker.rejectHunk(path, hunk) }
            }
        }
    }

    private fun simple(text: String, icon: javax.swing.Icon, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    override fun dispose() {
        uiScope.cancel()
    }

    companion object {
        private const val DIFF_PLACE = "OOAssistantReview"
        private const val UNIFIED_DEFAULT_KEY = "oo.assistant.review.unifiedDefaultApplied"

        /** Einmalig Unified als Standard setzen; wechselt der Nutzer danach auf Side-by-side, merkt sich die Plattform das. */
        private fun applyUnifiedDefaultOnce() {
            val props = PropertiesComponent.getInstance()
            if (props.getBoolean(UNIFIED_DEFAULT_KEY)) return
            DiffSettingsHolder.DiffSettings.getSettings(DIFF_PLACE).diffToolsOrder = listOf(UnifiedDiffTool::class.java.canonicalName)
            props.setValue(UNIFIED_DEFAULT_KEY, true)
        }
    }
}
