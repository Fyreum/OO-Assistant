package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JPanel

/** Code-Block mit IDE-Syntax-Highlighting, Kopieren und Einfügen an Cursor. */
class CodeBlockView(private val project: Project, language: String, code: String) : JPanel(BorderLayout()) {

    var language: String = language
        private set
    private var code: String = code
    private var expanded = false
    private val fileType: FileType = fileTypeFor(language)
    private val langLabel = JBLabel(language.ifBlank { "code" }).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }
    private val expandLink = ActionLink("") { expanded = !expanded; updateExpand() }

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
                additionalColumnsCount = 1
                isCaretRowShown = false
                isRightMarginShown = false
                isIndentGuidesShown = false
            }
            editor.backgroundColor = EditorColorsManager.getInstance().globalScheme.defaultBackground
            editor.setBorder(JBUI.Borders.empty(4, 6))
            return editor
        }

        override fun getPreferredSize(): Dimension {
            val pref = super.getPreferredSize()
            if (expanded) return pref
            val lineHeight = editor?.lineHeight ?: JBUI.scale(18)
            val maxHeight = lineHeight * COLLAPSED_LINES + JBUI.scale(12)
            return Dimension(pref.width, minOf(pref.height, maxHeight))
        }
    }.apply {
        setOneLineMode(false)
        isViewer = true
    }

    init {
        border = JBUI.Borders.customLine(JBColor.border(), 1)
        val header = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = UIUtil.getPanelBackground()
            border = JBUI.Borders.empty(2, 6)
            add(langLabel, BorderLayout.WEST)
            val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(expandLink)
                add(iconButton(AllIcons.Actions.Copy, "Kopieren") {
                    CopyPasteManager.getInstance().setContents(StringSelection(this@CodeBlockView.code))
                })
                add(iconButton(AllIcons.Actions.MenuPaste, "An Cursor einfügen") { insertAtCaret() })
            }
            add(actions, BorderLayout.EAST)
        }
        add(header, BorderLayout.NORTH)
        add(field, BorderLayout.CENTER)
        updateExpand()
    }

    fun update(newCode: String) {
        if (newCode == code) return
        code = newCode
        field.text = newCode
        updateExpand()
        revalidate()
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
        WriteCommandAction.writeCommandAction(project).withName("OO-Assistant: Code einfügen").run<RuntimeException> {
            val caret = editor.caretModel.primaryCaret
            if (caret.hasSelection()) editor.document.replaceString(caret.selectionStart, caret.selectionEnd, code)
            else editor.document.insertString(caret.offset, code)
        }
    }

    private fun iconButton(icon: javax.swing.Icon, tooltip: String, action: () -> Unit) = JButton(icon).apply {
        toolTipText = tooltip
        isBorderPainted = false
        isContentAreaFilled = false
        isFocusable = false
        preferredSize = Dimension(JBUI.scale(22), JBUI.scale(22))
        addActionListener { action() }
    }

    companion object {
        private const val COLLAPSED_LINES = 30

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
