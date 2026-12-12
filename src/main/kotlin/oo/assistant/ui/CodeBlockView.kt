package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import oo.assistant.chat.ChatService
import oo.assistant.sandbox.ProjectSandbox
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * Code-Block mit IDE-Syntax-Highlighting, Kopieren, Einfügen an Cursor und – in Antworten des Assistenten –
 * „Anwenden“ (Agent arbeitet den Block in eine Datei ein, Ergebnis im Review) bzw. „Als neue Datei anlegen“.
 */
class CodeBlockView(
    private val project: Project,
    language: String,
    code: String,
    /** Vermutete Zieldatei (aus Info-Zeile bzw. Text davor); nur Vorschlag. */
    var pathHint: String? = null,
    private val applicable: Boolean = true,
) : RoundedPanel(BorderLayout(), ChatTheme.RADIUS, ChatTheme.codeBackground, ChatTheme.cardBorder) {

    var language: String = language
        private set
    private var code: String = code
    private var expanded = false
    private val fileType: FileType = fileTypeFor(language)
    private val langLabel = JBLabel(language.ifBlank { "code" }).apply {
        foreground = ChatTheme.muted
        font = ChatTheme.smallFont()
    }
    private val expandLink = FlatButton(surface = 1) { expanded = !expanded; updateExpand() }.apply { foreground = ChatTheme.muted }

    private val field = object : EditorTextField(code, project, fileType) {
        override fun createEditor(): EditorEx {
            val editor = super.createEditor()
            editor.setVerticalScrollbarVisible(true)
            editor.setHorizontalScrollbarVisible(true)
            editor.settings.apply {
                isLineNumbersShown = false
                isFoldingOutlineShown = false
                isUseSoftWraps = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
                isCaretRowShown = false
                isRightMarginShown = false
                isIndentGuidesShown = false
            }
            editor.colorsScheme.editorFontSize = ChatTheme.codeFontSize().roundToInt()
            editor.backgroundColor = ChatTheme.codeBackground
            editor.setBorder(JBUI.Borders.empty())
            editor.scrollPane.border = JBUI.Borders.empty()
            editor.scrollPane.horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            editor.scrollPane.viewport.addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = updateHorizontalScrollbar()
            })
            // Neuer Editor (auch nach erneutem addNotify): nach dem ersten Layout prüfen
            scheduleScrollbarUpdate()
            editor.scrollPane.verticalScrollBarPolicy = javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            return editor
        }

        override fun getPreferredSize(): Dimension {
            val pref = super.getPreferredSize()
            if (expanded) return pref
            val lineHeight = editor?.lineHeight ?: JBUI.scale(18)
            val maxHeight = lineHeight * COLLAPSED_LINES + JBUI.scale(16)
            return Dimension(pref.width, minOf(pref.height, maxHeight))
        }
    }.apply {
        setOneLineMode(false)
        isViewer = true
    }

    /** Prüfung der horizontalen Scrollbar ist bereits für den nächsten EDT-Durchlauf eingeplant. */
    private var scrollbarUpdatePending = false

    init {
        // Innenabstand >= Radius*(1-1/sqrt 2): Inhalt bleibt innerhalb der abgerundeten Ecken
        border = JBUI.Borders.empty(INSET)
        field.border = JBUI.Borders.empty()
        // Der Viewport meldet nicht jede Größenänderung (z. B. erstes Layout, schmaleres Fenster):
        // daher auch bei Größenänderung des Felds und des Blocks selbst prüfen
        val resizeListener = object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = scheduleScrollbarUpdate()
            override fun componentShown(e: ComponentEvent) = scheduleScrollbarUpdate()
        }
        field.addComponentListener(resizeListener)
        addComponentListener(resizeListener)
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(2, ChatTheme.PAD_H - INSET, 0, 0)
            add(langLabel, BorderLayout.WEST)
            val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(expandLink)
                add(iconButton(AllIcons.Actions.Copy, "Kopieren", surface = 1) {
                    CopyPasteManager.getInstance().setContents(StringSelection(this@CodeBlockView.code))
                })
                add(iconButton(AllIcons.Actions.MenuPaste, "An Cursor einfügen", surface = 1) { insertAtCaret() })
                if (applicable) {
                    lateinit var apply: FlatButton
                    apply = iconButton(AllIcons.Actions.Diff, "In Datei übernehmen…", surface = 1) { showApplyMenu(apply) }
                    add(apply)
                }
            }
            add(actions, BorderLayout.EAST)
        }
        add(header, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(2, ChatTheme.PAD_H - INSET, ChatTheme.PAD_V - INSET, ChatTheme.PAD_H - INSET)
            add(field, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        updateExpand()
    }

    fun update(newCode: String) {
        if (newCode == code) return
        code = newCode
        field.text = newCode
        updateExpand()
        updateHorizontalScrollbar()
        scheduleScrollbarUpdate()
        revalidate()
    }

    override fun addNotify() {
        super.addNotify()
        scheduleScrollbarUpdate()
    }

    /** Prüft nach dem anstehenden Layout (gebündelt, höchstens einmal pro EDT-Durchlauf). */
    private fun scheduleScrollbarUpdate() {
        if (scrollbarUpdatePending) return
        scrollbarUpdatePending = true
        SwingUtilities.invokeLater {
            scrollbarUpdatePending = false
            updateHorizontalScrollbar()
        }
    }

    /**
     * Der Editor meldet eine Mindestbreite (~80 Spalten) unabhängig vom Inhalt; die Scrollbar daher nur zeigen,
     * wenn die längste Zeile tatsächlich breiter als der sichtbare Bereich ist.
     */
    private fun updateHorizontalScrollbar() {
        val editor = field.editor as? EditorEx ?: return
        if (editor.isDisposed) return
        val viewport = editor.scrollPane.viewport
        // Vor dem ersten Layout des Viewports die Feldbreite verwenden
        val available = viewport.width.takeIf { it > 0 } ?: (field.width - field.insets.left - field.insets.right)
        if (available <= 0) return
        val widest = runReadActionBlocking {
            val doc = editor.document
            (0 until doc.lineCount).maxOfOrNull { editor.offsetToXY(doc.getLineEndOffset(it)).x } ?: 0
        }
        val policy = if (widest + JBUI.scale(4) > available) javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        else javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        if (editor.scrollPane.horizontalScrollBarPolicy != policy) {
            editor.scrollPane.horizontalScrollBarPolicy = policy
            field.revalidate()
        }
    }

    private fun updateExpand() {
        val lines = code.count { it == '\n' } + 1
        expandLink.isVisible = lines > COLLAPSED_LINES
        expandLink.text = if (expanded) "Einklappen" else "Alle $lines Zeilen"
        field.revalidate()
    }

    private fun insertAtCaret() {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
        if (!editor.document.isWritable) return
        WriteCommandAction.writeCommandAction(project).withName("OO Assistant: Code einfügen").run<RuntimeException> {
            val caret = editor.caretModel.primaryCaret
            if (caret.hasSelection()) editor.document.replaceString(caret.selectionStart, caret.selectionEnd, code)
            else editor.document.insertString(caret.offset, code)
        }
    }

    // ------------------------------------------------------------------ Anwenden

    private sealed interface ApplyTarget {
        val text: String
        data class Into(val path: String, override val text: String) : ApplyTarget
        data object Choose : ApplyTarget { override val text = "Andere Datei wählen…" }
        data object LetAgentDecide : ApplyTarget { override val text = "Zieldatei vom Agenten bestimmen lassen" }
        data class NewFile(val suggestion: String?) : ApplyTarget { override val text = "Als neue Datei anlegen…" }
    }

    private fun showApplyMenu(anchor: java.awt.Component) {
        val sandbox = ProjectSandbox.get(project)
        val hint = pathHint
        val hintExists = hint != null && runCatching { sandbox.findForRead(hint).let { !it.isDirectory } }.getOrDefault(false)
        val active = FileEditorManager.getInstance(project).selectedEditor?.file
            ?.takeIf { it.isValid && !it.isDirectory && it.isInLocalFileSystem && sandbox.isReadAllowed(it) }
            ?.let { sandbox.relativePath(it) }
        val targets = buildList<ApplyTarget> {
            if (hint != null && hintExists) add(ApplyTarget.Into(hint, "In $hint übernehmen"))
            if (active != null && active != hint) add(ApplyTarget.Into(active, "In aktive Datei ${active.substringAfterLast('/')} übernehmen"))
            add(ApplyTarget.Choose)
            add(ApplyTarget.LetAgentDecide)
            add(ApplyTarget.NewFile(hint?.takeIf { !hintExists }))
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(targets)
            .setRenderer(com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<ApplyTarget> { noHtml(it.text) })
            .setItemChosenCallback { target ->
                when (target) {
                    is ApplyTarget.Into -> apply(target.path)
                    ApplyTarget.Choose -> chooseTarget()?.let { apply(it) }
                    ApplyTarget.LetAgentDecide -> apply(null)
                    is ApplyTarget.NewFile -> createFile(target.suggestion)
                }
            }
            .createPopup()
            .showUnderneathOf(anchor)
    }

    /** Agent (Code-Modus) arbeitet den Block ein; die Änderung erscheint im Review. */
    private fun apply(path: String?) {
        val service = ChatService.get(project)
        if (service.isRunning) {
            CodeCommandAction.notify(project, "OO Assistant arbeitet noch – bitte warten oder den laufenden Auftrag abbrechen.")
            return
        }
        if (!service.applyCodeBlock(code, language, path)) {
            CodeCommandAction.notify(project, "Der Codeblock konnte nicht übernommen werden (Modell gewählt?).")
        }
    }

    private fun chooseTarget(): String? {
        val sandbox = ProjectSandbox.get(project)
        val base = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
        val file = FileChooser.chooseFile(FileChooserDescriptorFactory.singleFile().withTitle("Zieldatei wählen"), project, base) ?: return null
        if (!sandbox.isReadAllowed(file)) {
            Messages.showErrorDialog(project, "${file.name} liegt außerhalb des Projekts oder ist gesperrt.", "OO Assistant")
            return null
        }
        return sandbox.relativePath(file)
    }

    /**
     * Vom Nutzer ausgelöst: legt die Datei direkt mit dem Inhalt des Blocks an (ohne Modell) und öffnet sie.
     * Es gelten dieselben Sperren wie für den Agenten (Deny-/Schreibschutz-Listen, nur im Projekt).
     */
    private fun createFile(suggestion: String?) {
        val sandbox = ProjectSandbox.get(project)
        val rel = Messages.showInputDialog(project, "Pfad relativ zum Projektordner:", "Als neue Datei anlegen", null, suggestion.orEmpty(), null)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val path = try {
            sandbox.resolveForWrite(rel)
        } catch (e: RuntimeException) {
            Messages.showErrorDialog(project, "'$rel' kann nicht angelegt werden:\n${e.message}", "OO Assistant")
            return
        }
        if (java.nio.file.Files.exists(path)) {
            Messages.showErrorDialog(project, "'$rel' existiert bereits. Nutze „In … übernehmen“, um den Block einzuarbeiten.", "OO Assistant")
            return
        }
        var created: com.intellij.openapi.vfs.VirtualFile? = null
        try {
            WriteCommandAction.writeCommandAction(project).withName("OO Assistant: Datei anlegen").run<java.io.IOException> {
                val dir = VfsUtil.createDirectoryIfMissing(path.parent.toString().replace('\\', '/')) ?: throw java.io.IOException("Ordner kann nicht angelegt werden.")
                created = dir.createChildData(this, path.fileName.toString()).also {
                    VfsUtil.saveText(it, if (code.endsWith("\n")) code else code + "\n")
                }
            }
        } catch (e: java.io.IOException) {
            Messages.showErrorDialog(project, "'$rel' konnte nicht angelegt werden:\n${e.message}", "OO Assistant")
            return
        }
        created?.let { OpenFileDescriptor(project, it).navigate(true) }
    }

    companion object {
        private const val COLLAPSED_LINES = 30
        private const val INSET = 4

        private val aliases = mapOf(
            "php" to "php", "js" to "js", "javascript" to "js", "ts" to "ts", "typescript" to "ts", "jsx" to "jsx", "tsx" to "tsx",
            "json" to "json", "xml" to "xml", "html" to "html", "twig" to "twig", "blade" to "blade.php", "css" to "css", "scss" to "scss",
            "sql" to "sql", "yaml" to "yml", "yml" to "yml", "sh" to "sh", "bash" to "sh", "shell" to "sh", "md" to "md", "markdown" to "md",
            "kotlin" to "kt", "kt" to "kt", "java" to "java", "python" to "py", "py" to "py", "diff" to "diff", "patch" to "patch",
            "ini" to "ini", "dockerfile" to "Dockerfile", "vue" to "vue", "neon" to "neon", "phtml" to "phtml",
        )

        fun fileTypeFor(language: String): FileType {
            val ext = aliases[language.lowercase()] ?: language.lowercase()
            if (ext.isBlank()) return PlainTextFileType.INSTANCE
            val manager = FileTypeManager.getInstance()
            val byExt = manager.getFileTypeByExtension(ext)
            if (byExt != com.intellij.openapi.fileTypes.UnknownFileType.INSTANCE) return byExt
            return manager.getFileTypeByFileName(ext).takeIf { it != com.intellij.openapi.fileTypes.UnknownFileType.INSTANCE }
                ?: PlainTextFileType.INSTANCE
        }
    }
}
