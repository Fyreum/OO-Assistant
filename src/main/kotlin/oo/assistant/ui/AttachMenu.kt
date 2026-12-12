package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import oo.assistant.agent.ScopedRule
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.SpecialContext
import oo.assistant.chat.SpecialKind
import oo.assistant.sandbox.ProjectSandbox
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.event.DocumentEvent

/**
 * Menü des Plus-Buttons: Suchfeld, Kontextquellen (aktuelle Datei, Auswahl, Dateien/Ordner, Symbole, …)
 * und zuletzt geöffnete Dateien. Beim Tippen werden Projektdateien über den Datei-Index gesucht.
 */
class AttachMenu(
    private val project: Project,
    private val onAttach: (AttachmentRef) -> Unit,
    private val onChooseFile: () -> Unit,
    private val onChooseSymbol: () -> Unit,
    /** Projektregeln aus `.oo-assistant/rules/`, die nicht immer gelten (manuell bzw. mit Dateimuster). */
    private val rules: List<ScopedRule> = emptyList(),
    /** VCS-Modul aktiv: „Lokale Änderungen“ anbieten. */
    private val localChangesAvailable: Boolean = false,
    /** Bild aus der Zwischenablage anhängen (nur angeboten, wenn dort ein Bild liegt). */
    private val onPasteImage: (() -> Unit)? = null,
    /** Bilddatei wählen. */
    private val onChooseImage: (() -> Unit)? = null,
) {
    private sealed interface Entry
    private class Action(val text: String, val icon: Icon, val hint: String? = null, val submenu: Boolean = false, val run: () -> Unit) : Entry
    private class Header(val text: String) : Entry
    private class FileItem(val file: VirtualFile, val rel: String) : Entry

    private val sandbox = ProjectSandbox.get(project)
    private val icons = HashMap<VirtualFile, Icon>()
    private val model = CollectionListModel<Entry>()
    private val list = JBList(model)
    private val search = SearchTextField(false)
    private var popup: JBPopup? = null
    private var generation = 0
    private lateinit var actions: List<Action>
    private lateinit var recent: List<FileItem>

    fun show(anchor: JComponent) {
        val panel = buildPanel()
        val created = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, search.textEditor)
            .setRequestFocus(true)
            .setFocusable(true)
            .setCancelOnClickOutside(true)
            .setMovable(false)
            .setResizable(false)
            .createPopup()
        popup = created
        (anchor as? FlatButton)?.active = true
        created.addListener(object : com.intellij.openapi.ui.popup.JBPopupListener {
            override fun onClosed(event: com.intellij.openapi.ui.popup.LightweightWindowEvent) {
                (anchor as? FlatButton)?.active = false
                generation++
            }
        })
        showAbove(created, anchor)
    }

    /** Inhalt des Popups (separat erzeugbar für die UI-Vorschau). */
    internal fun buildPanel(): JComponent {
        actions = baseActions()
        recent = recentFiles()

        list.cellRenderer = EntryRenderer()
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.border = JBUI.Borders.empty()
        list.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val index = list.locationToIndex(e.point)
                if (index >= 0 && model.getElementAt(index) !is Header && list.getCellBounds(index, index)?.contains(e.point) == true) {
                    list.selectedIndex = index
                }
            }
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                val index = list.locationToIndex(e.point)
                if (index >= 0 && list.getCellBounds(index, index)?.contains(e.point) == true) activate(model.getElementAt(index))
            }
        })

        search.textEditor.emptyText.text = "Suchen"
        search.textEditor.font = ChatTheme.font()
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuild(search.text.trim())
        })
        search.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> { move(1); e.consume() }
                    KeyEvent.VK_UP -> { move(-1); e.consume() }
                    KeyEvent.VK_ENTER -> { list.selectedValue?.let { activate(it) }; e.consume() }
                }
            }
        })

        rebuild("")
        val scroll = JBScrollPane(list).apply {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            // Feste Größe aus der Startliste, damit das Popup beim Suchen nicht springt
            preferredSize = Dimension(JBUI.scale(340), list.preferredSize.height.coerceIn(JBUI.scale(160), JBUI.scale(440)))
        }
        return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border = JBUI.Borders.empty(6)
            add(search, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    private fun baseActions(): List<Action> {
        val result = mutableListOf<Action>()
        val manager = FileEditorManager.getInstance(project)
        val current = manager.selectedEditor?.file?.takeIf { it.isValid && !it.isDirectory && sandbox.isReadAllowed(it) }
        if (current != null) {
            result += Action("Aktuelle Datei", iconOf(current), hint = current.name) { onAttach(AttachmentRef(sandbox.relativePath(current))) }
        }
        val editor = manager.selectedTextEditor
        val editorFile = editor?.virtualFile
        val selection = if (editor != null && editorFile != null && sandbox.isReadAllowed(editorFile)) selectionRef(editor, sandbox.relativePath(editorFile)) else null
        if (selection != null && editorFile != null) {
            result += Action("Auswahl", AllIcons.Actions.Selectall, hint = "${editorFile.name} ${selection.lineRange}") { onAttach(selection) }
        }
        result += Action("Dateien und Ordner", AllIcons.Nodes.Folder, submenu = true) { onChooseFile() }
        result += Action("Symbole", AllIcons.Json.Object, submenu = true) { onChooseSymbol() }
        if (onPasteImage != null && ImageClipboard.hasImage()) {
            result += Action("Bild aus Zwischenablage", AllIcons.Actions.MenuPaste, hint = "Screenshot") { onPasteImage.invoke() }
        }
        if (onChooseImage != null) {
            result += Action("Bilddatei", AllIcons.FileTypes.Image, hint = "PNG, JPEG, GIF, BMP", submenu = true) { onChooseImage.invoke() }
        }
        val open = manager.openFiles.filter { it.isValid && !it.isDirectory && sandbox.isReadAllowed(it) }
        if (open.size > 1) {
            result += Action("Alle geöffneten Dateien", AllIcons.Actions.ListFiles, hint = "${open.size} Dateien") {
                open.forEach { onAttach(AttachmentRef(sandbox.relativePath(it))) }
            }
        }
        result += Action("Projektstruktur", AllIcons.Actions.ProjectDirectory) { onAttach(AttachmentRef(".", isDirectory = true)) }
        if (localChangesAvailable) {
            result += Action("Lokale Änderungen", AllIcons.Vcs.Changelist, hint = "nicht committeter Diff") {
                onAttach(AttachmentRef("", special = SpecialContext(SpecialKind.LOCAL_CHANGES)))
            }
        }
        for (rule in rules) {
            val hint = rule.description ?: rule.patterns.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "manuell"
            result += Action("Regel: ${rule.name}", AllIcons.FileTypes.Text, hint = hint) {
                onAttach(AttachmentRef("", special = SpecialContext(SpecialKind.RULE, rule.name)))
            }
        }
        return result
    }

    private fun recentFiles(): List<FileItem> =
        EditorHistoryManager.getInstance(project).fileList.asReversed()
            .filter { it.isValid && !it.isDirectory && sandbox.isReadAllowed(it) }
            .take(8)
            .map { FileItem(it, sandbox.relativePath(it)) }

    private fun rebuild(query: String) {
        val gen = ++generation
        val matchingActions = if (query.isEmpty()) actions else actions.filter { it.text.contains(query, ignoreCase = true) }
        val files = if (query.isEmpty()) recent else recent.filter { it.rel.contains(query, ignoreCase = true) }
        show(matchingActions, if (query.isEmpty()) "Zuletzt geöffnet" else "Dateien", files)
        if (query.length < 2) return
        ReadAction.nonBlocking<List<FileItem>> { searchFiles(query) }
            .expireWhen { gen != generation }
            .finishOnUiThread(ModalityState.any()) { found ->
                if (gen == generation) {
                    val merged = (files + found).distinctBy { it.file }.take(MAX_RESULTS)
                    show(matchingActions, "Dateien", merged)
                }
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun show(actions: List<Action>, header: String, files: List<FileItem>) {
        val entries = mutableListOf<Entry>()
        entries += actions
        if (files.isNotEmpty()) {
            entries += Header(header)
            entries += files
        }
        model.replaceAll(entries)
        val first = entries.indexOfFirst { it !is Header }
        if (first >= 0) list.selectedIndex = first
    }

    private fun searchFiles(query: String): List<FileItem> {
        val scope = GlobalSearchScope.projectScope(project)
        val names = mutableListOf<String>()
        FilenameIndex.processAllFileNames({ name ->
            if (name.contains(query, ignoreCase = true)) names += name
            names.size < 300
        }, scope, null)
        val sorted = names.sortedWith(compareBy<String> { !it.startsWith(query, ignoreCase = true) }.thenBy { it.length })
        val result = mutableListOf<FileItem>()
        for (name in sorted) {
            for (file in FilenameIndex.getVirtualFilesByName(name, scope)) {
                if (sandbox.isReadAllowed(file)) result += FileItem(file, sandbox.relativePath(file))
            }
            if (result.size >= MAX_RESULTS) break
        }
        return result
    }

    private fun move(delta: Int) {
        if (model.size == 0) return
        var index = list.selectedIndex
        repeat(model.size) {
            index = (index + delta + model.size) % model.size
            if (model.getElementAt(index) !is Header) {
                list.selectedIndex = index
                list.ensureIndexIsVisible(index)
                return
            }
        }
    }

    private fun activate(entry: Entry) {
        when (entry) {
            is Header -> return
            is Action -> {
                popup?.cancel()
                entry.run()
            }
            is FileItem -> {
                popup?.cancel()
                onAttach(AttachmentRef(entry.rel, isDirectory = entry.file.isDirectory))
            }
        }
    }

    private fun iconOf(file: VirtualFile): Icon = icons.getOrPut(file) { FileIcons.forPath(project, sandbox.relativePath(file), file.isDirectory) }

    /** Zeilen mit abgerundeter Auswahl, Untermenü-Pfeil und grauem Zusatztext. */
    private inner class EntryRenderer : ListCellRenderer<Entry> {
        private var selectedRow = false
        private val row = object : JPanel(BorderLayout(JBUI.scale(6), 0)) {
            override fun paintComponent(g: Graphics) {
                if (selectedRow) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        g2.color = UIUtil.getListSelectionBackground(true)
                        val arc = JBUI.scale(ChatTheme.RADIUS_SMALL * 2).toFloat()
                        g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
                    } finally {
                        g2.dispose()
                    }
                }
            }
        }.apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 8)
        }
        private val label = JBLabel().apply { iconTextGap = JBUI.scale(8) }
        private val chevron = JBLabel(AllIcons.General.ChevronRight)
        private val header = JBLabel().apply { border = JBUI.Borders.empty(10, 8, 4, 8) }

        init {
            row.add(label, BorderLayout.CENTER)
            row.add(chevron, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out Entry>, value: Entry, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
            if (value is Header) {
                header.text = value.text
                header.font = ChatTheme.smallFont()
                header.foreground = ChatTheme.muted
                return header
            }
            selectedRow = isSelected
            val fg = if (isSelected) UIUtil.getListSelectionForeground(true) else ChatTheme.foreground
            val hintColor = if (isSelected) fg else ChatTheme.muted
            label.font = ChatTheme.font()
            label.foreground = fg
            when (value) {
                is Action -> {
                    label.icon = value.icon
                    label.text = html(value.text, value.hint, hintColor)
                    chevron.isVisible = value.submenu
                }
                is FileItem -> {
                    label.icon = iconOf(value.file)
                    label.text = html(value.file.name, value.rel.substringBeforeLast('/', "").ifEmpty { null }, hintColor)
                    chevron.isVisible = false
                }
            }
            return row
        }

        private fun html(text: String, hint: String?, hintColor: java.awt.Color): String = buildString {
            append("<html><nobr>").append(StringUtil.escapeXmlEntities(text))
            if (hint != null) {
                append("&nbsp;&nbsp;<span style=\"color:").append(ColorUtil.toHtmlColor(hintColor)).append("\">")
                append(StringUtil.escapeXmlEntities(hint)).append("</span>")
            }
            append("</nobr></html>")
        }
    }

    companion object {
        private const val MAX_RESULTS = 40
    }
}
