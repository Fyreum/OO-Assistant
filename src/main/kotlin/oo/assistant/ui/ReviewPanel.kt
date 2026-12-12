package oo.assistant.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.icons.AllIcons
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
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import oo.assistant.changes.ChangeKind
import oo.assistant.changes.ChangeTracker
import oo.assistant.changes.PendingChange
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.DefaultListModel
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

/**
 * Review aller Agent-Änderungen: Dateiliste + Diff (Original ↔ aktueller Stand).
 * Annehmen/Verwerfen pro Datei, pro Abschnitt (Cursor im Diff) oder alles.
 * Die rechte Seite ist das echte Dokument – die Revert-Pfeile des Diff-Viewers funktionieren ebenfalls.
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
            }
        }
        emptyText.text = "Keine offenen Agent-Änderungen"
    }
    private val diffPanel: DiffRequestPanel = DiffManager.getInstance().createRequestPanel(project, this, null)
    private val summary = JBLabel().apply { border = JBUI.Borders.empty(0, 8) }
    private var preferredPath: String? = initialPath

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

        list.addListSelectionListener { if (!it.valueIsAdjusting) showDiff(selected()) }
        tracker.addListener(this) { SwingUtilities.invokeLater { refresh() } }
        refresh()
    }

    fun refresh() {
        // Nur lesend – darf daher in jeder Modalität laufen (auch während der modale Dialog offen ist).
        uiScope.launch(ModalityState.any().asContextElement()) {
            val previous = preferredPath?.also { preferredPath = null } ?: selected()?.path
            val changes = tracker.pendingChanges()
            model.clear()
            changes.forEach { model.addElement(it) }
            summary.text = if (changes.isEmpty()) "Keine offenen Änderungen" else
                "${changes.size} Datei(en)  +${changes.sumOf { it.added }} −${changes.sumOf { it.removed }}"
            val index = changes.indexOfFirst { it.path == previous }.takeIf { it >= 0 } ?: if (changes.isNotEmpty()) 0 else -1
            if (index >= 0) list.selectedIndex = index else showDiff(null)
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

    private fun showDiff(change: PendingChange?) {
        if (change == null) {
            diffPanel.setRequest(null)
            return
        }
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.path.substringAfterLast('/'))
        val left: DiffContent = if (change.snapshot.existed) factory.create(project, change.snapshot.original.orEmpty(), fileType) else factory.createEmpty()
        val file = project.basePath?.let { LocalFileSystem.getInstance().findFileByNioFile(Path.of(it).resolve(change.path)) }
        val right: DiffContent = when {
            file == null || change.kind == ChangeKind.DELETED -> factory.createEmpty()
            else -> factory.create(project, file)
        }
        val request = SimpleDiffRequest(change.path, left, right, "Vor dem Agenten", "Aktuell (Agent)")
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf<AnAction>(HunkAction(change, accept = true), HunkAction(change, accept = false)))
        diffPanel.setRequest(request)
    }

    private inner class HunkAction(private val change: PendingChange, private val accept: Boolean) : DumbAwareAction(
        if (accept) "Abschnitt übernehmen" else "Abschnitt verwerfen",
        "Änderungsabschnitt am Cursor ${if (accept) "übernehmen" else "auf das Original zurücksetzen"}",
        if (accept) AllIcons.Actions.Checked else AllIcons.Actions.Rollback,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun actionPerformed(e: AnActionEvent) {
            val editor = e.getData(DiffDataKeys.CURRENT_EDITOR) ?: e.getData(CommonDataKeys.EDITOR) ?: return
            val line = editor.caretModel.logicalPosition.line
            val file = project.basePath?.let { LocalFileSystem.getInstance().findFileByNioFile(Path.of(it).resolve(change.path)) }
            val currentDoc = file?.let { FileDocumentManager.getInstance().getDocument(it) }
            val onRight = currentDoc != null && editor.document == currentDoc
            val original = change.snapshot.original.orEmpty()
            val current = currentDoc?.text ?: ""
            val hunk = tracker.hunks(original, current).firstOrNull { h ->
                if (onRight) line in h.start2 until maxOf(h.end2, h.start2 + 1) else line in h.start1 until maxOf(h.end1, h.start1 + 1)
            } ?: return
            launchAction {
                if (accept) tracker.acceptHunk(change.path, hunk) else tracker.rejectHunk(change.path, hunk)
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
}
