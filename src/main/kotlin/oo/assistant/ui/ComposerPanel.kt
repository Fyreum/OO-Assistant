package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.ide.util.gotoByName.ChooseByNamePopup
import com.intellij.ide.util.gotoByName.ChooseByNamePopupComponent
import com.intellij.ide.util.gotoByName.GotoFileModel
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileSystemItem
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.sandbox.ProjectSandbox
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.Transferable
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.TransferHandler

/** Eingabebereich: Text, Anhänge (@, Drag & Drop), Modus, Modell, Senden/Stopp. */
class ComposerPanel(
    private val project: Project,
    private val onSend: () -> Unit,
    private val onStop: () -> Unit,
) : JPanel(BorderLayout()) {

    private val service = ChatService.get(project)
    val input = JBTextArea(3, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        emptyText.text = "Nachricht… (Enter senden, Shift+Enter neue Zeile, @ Datei anhängen)"
        border = JBUI.Borders.empty(6)
    }
    val modeCombo = ComboBox(ChatMode.entries.toTypedArray()).apply {
        toolTipText = "Ask: Fragen (lesend) · Plan: Umsetzungsplan (lesend) · Code: Änderungen umsetzen"
    }
    val modelCombo = ComboBox<String>().apply {
        isEditable = true
        prototypeDisplayValue = "claude-sonnet-xx-xxxx"
        toolTipText = "Modell (über LiteLLM)"
    }
    val includeEditor = JBCheckBox("Editor-Kontext", true).apply {
        toolTipText = "Aktive Datei und Auswahl mitsenden"
        font = JBFont.small()
    }
    val statusLabel = JBLabel().apply { font = JBFont.small(); foreground = UIUtil.getContextHelpForeground() }
    private val chips = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply { isOpaque = false }
    private val sendButton = JButton("Senden", AllIcons.Actions.Execute)
    private var running = false

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(4))
        val scroll = JBScrollPane(input).apply {
            preferredSize = Dimension(100, JBUI.scale(80))
            border = JBUI.Borders.customLine(JBColor.border(), 1)
        }
        val attachButton = JButton(AllIcons.General.Add).apply {
            toolTipText = "Datei anhängen (@)"
            isFocusable = false
            addActionListener { chooseFile() }
        }
        val bottom = JPanel(BorderLayout()).apply {
            isOpaque = false
            val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(modeCombo); add(modelCombo); add(attachButton); add(includeEditor)
            }
            add(left, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(statusLabel); add(sendButton)
            }, BorderLayout.EAST)
        }
        add(chips, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(bottom, BorderLayout.SOUTH)

        sendButton.addActionListener { if (running) onStop() else onSend() }
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown && !e.isControlDown) {
                    e.consume()
                    if (!running) onSend()
                }
            }

            override fun keyTyped(e: KeyEvent) {
                if (e.keyChar == '@') {
                    val pos = input.caretPosition
                    val before = if (pos > 0) input.text[pos - 1] else ' '
                    if (before.isWhitespace()) {
                        e.consume()
                        chooseFile()
                    }
                }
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

    fun setRunning(value: Boolean) {
        running = value
        sendButton.text = if (value) "Stopp" else "Senden"
        sendButton.icon = if (value) AllIcons.Actions.Suspend else AllIcons.Actions.Execute
        modeCombo.isEnabled = !value
        modelCombo.isEnabled = !value
    }

    fun refreshChips() {
        chips.removeAll()
        for (ref in service.pendingAttachments) {
            chips.add(AttachmentChip(ref) { service.removeAttachment(ref) })
        }
        chips.isVisible = chips.componentCount > 0
        chips.revalidate()
        chips.repaint()
    }

    fun addFile(file: VirtualFile) {
        val sandbox = ProjectSandbox.get(project)
        if (!sandbox.isReadAllowed(file)) {
            statusLabel.text = "Gesperrt: ${file.name}"
            return
        }
        service.addAttachment(AttachmentRef(sandbox.relativePath(file), isDirectory = file.isDirectory))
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

    private class AttachmentChip(ref: AttachmentRef, onRemove: () -> Unit) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), 0)) {
        init {
            isOpaque = true
            background = JBColor(0xE8EEF7, 0x353B45)
            border = JBUI.Borders.empty(1, 6, 1, 2)
            add(JBLabel(ref.label, if (ref.isDirectory) AllIcons.Nodes.Folder else AllIcons.FileTypes.Any_type, JBLabel.LEFT).apply {
                font = JBFont.small(); toolTipText = ref.path
            })
            add(JButton(AllIcons.Actions.Close).apply {
                isBorderPainted = false; isContentAreaFilled = false; isFocusable = false
                preferredSize = Dimension(JBUI.scale(16), JBUI.scale(16))
                toolTipText = "Entfernen"
                addActionListener { onRemove() }
            })
        }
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

/** FlowLayout, das umbricht und die Höhe korrekt meldet. */
class WrapLayout(align: Int, hgap: Int, vgap: Int) : FlowLayout(align, hgap, vgap) {
    override fun preferredLayoutSize(target: java.awt.Container): Dimension = layoutSize(target)
    override fun minimumLayoutSize(target: java.awt.Container): Dimension = layoutSize(target)

    private fun layoutSize(target: java.awt.Container): Dimension {
        val maxWidth = (target.parent?.width ?: target.width).takeIf { it > 0 } ?: Int.MAX_VALUE
        val insets = target.insets
        val available = maxWidth - insets.left - insets.right - hgap * 2
        var width = 0
        var height = insets.top + insets.bottom + vgap
        var rowWidth = 0
        var rowHeight = 0
        for (c in target.components.filter { it.isVisible }) {
            val d = c.preferredSize
            if (rowWidth + d.width > available && rowWidth > 0) {
                width = maxOf(width, rowWidth); height += rowHeight + vgap
                rowWidth = 0; rowHeight = 0
            }
            rowWidth += d.width + hgap
            rowHeight = maxOf(rowHeight, d.height)
        }
        width = maxOf(width, rowWidth)
        height += rowHeight + vgap
        return Dimension(width + insets.left + insets.right, height)
    }
}
