package oo.assistant.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Bestätigung eines Tool-Aufrufs mit scrollbaren, ungekürzten Details. Beide Texte stammen teils vom Modell und werden
 * deshalb nur als reiner Text angezeigt.
 */
class ToolConfirmDialog(project: Project, message: String, details: String) : DialogWrapper(project) {
    private val messageArea = textArea(message).apply {
        isOpaque = false
        border = JBUI.Borders.emptyBottom(8)
        font = UIUtil.getLabelFont()
        columns = COLUMNS
    }
    internal val detailsArea = textArea(details).apply {
        font = JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, UIUtil.getLabelFont().size))
        margin = JBUI.insets(6)
    }

    init {
        title = "OO Assistant"
        setOKButtonText("Erlauben")
        setCancelButtonText("Ablehnen")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        add(messageArea, BorderLayout.NORTH)
        add(JBScrollPane(detailsArea).apply { preferredSize = JBUI.size(640, 360) }, BorderLayout.CENTER)
    }

    private fun textArea(content: String) = JBTextArea(content).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
    }

    private companion object {
        const val COLUMNS = 70
    }
}
