package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.llm.ToolCall
import oo.assistant.tools.ToolResult
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

private val USER_BG = JBColor(0xEEF3FB, 0x2C3340)
private val TOOL_BG = JBColor(0xF6F7F9, 0x2A2C2F)
private val ERROR_FG = JBColor(0xC7222D, 0xFF6B68)

class UserMessageView(text: String, attachments: List<String>, mode: ChatMode?) : JPanel(StackLayout(JBUI.scale(4))) {
    init {
        isOpaque = true
        background = USER_BG
        border = JBUI.Borders.compound(RoundedLineBorder(JBColor.border(), 8), JBUI.Borders.empty(6, 10))
        add(JBLabel("Du" + (mode?.let { " · ${it.label}" } ?: "")).apply {
            font = JBFont.small().asBold(); foreground = UIUtil.getContextHelpForeground()
        })
        add(WrappingHtmlPane().apply { setHtml(MarkdownHtml.plain(text)) })
        if (attachments.isNotEmpty()) {
            add(JBLabel("📎 " + attachments.joinToString(", ")).apply {
                font = JBFont.small(); foreground = UIUtil.getContextHelpForeground()
            })
        }
    }
}

class NoticeView(text: String, isError: Boolean) : JPanel(StackLayout()) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 4)
        add(WrappingHtmlPane().apply {
            font = JBFont.small()
            foreground = if (isError) ERROR_FG else UIUtil.getContextHelpForeground()
            setHtml(MarkdownHtml.plain((if (isError) "⚠ " else "ℹ ") + text))
        })
    }
}

/** Einklappbare Karte für einen Tool-Aufruf. */
class ToolCallView(val call: ToolCall, description: String) : JPanel(StackLayout(JBUI.scale(2))) {
    private val title = JBLabel()
    private val details = JBTextArea().apply {
        isEditable = false; lineWrap = true; isOpaque = false
        font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, JBUI.Fonts.smallFont().size)
        isVisible = false
        border = JBUI.Borders.empty(4, 18, 4, 4)
    }
    private val toggle = ActionLink("Details") { details.isVisible = !details.isVisible; revalidate() }
    private val baseText = "${icon(call.name)}  ${call.name}  ${description.take(120)}"

    init {
        isOpaque = true
        background = TOOL_BG
        border = JBUI.Borders.compound(RoundedLineBorder(JBColor.border(), 6), JBUI.Borders.empty(3, 8))
        title.text = "$baseText  …"
        title.font = JBFont.small()
        title.foreground = UIUtil.getContextHelpForeground()
        val head = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(title, BorderLayout.CENTER)
            add(toggle, BorderLayout.EAST)
        }
        toggle.font = JBFont.small()
        toggle.isVisible = false
        add(head)
        add(details)
    }

    var hasResult = false
        private set

    fun setResult(result: ToolResult) {
        hasResult = true
        title.text = "$baseText  –  ${result.summary ?: if (result.isError) "Fehler" else "ok"}"
        if (result.isError) title.foreground = ERROR_FG
        details.text = result.text.take(8000)
        toggle.isVisible = true
        revalidate()
    }

    private fun icon(name: String) = when {
        name.startsWith("search") || name.startsWith("find") -> "🔍"
        name.startsWith("read") || name.startsWith("get") || name.startsWith("list") -> "📄"
        name.startsWith("go_to") -> "➜"
        else -> "✏️"
    }
}

/** Antwort des Assistenten: Markdown-Text, Code-Blöcke und Tool-Karten. */
class AssistantMessageView(
    private val project: Project,
    private val onImplementPlan: (() -> Unit)? = null,
) : JPanel(StackLayout(JBUI.scale(6))) {

    private val segmentPanel = JPanel(StackLayout(JBUI.scale(6))).apply { isOpaque = false }
    private val toolPanel = JPanel(StackLayout(JBUI.scale(3))).apply { isOpaque = false }
    private val footer = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply { isOpaque = false; isVisible = false }
    private val segmentViews = mutableListOf<Pair<MarkdownSegments.Segment, JComponent>>()
    private val toolViews = LinkedHashMap<String, ToolCallView>()
    private var markdown: String = ""

    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 2)
        add(segmentPanel)
        add(toolPanel)
        add(footer)
    }

    fun setMarkdown(text: String) {
        if (text == markdown) return
        markdown = text
        val segments = MarkdownSegments.split(text)
        var i = 0
        while (i < segments.size) {
            val seg = segments[i]
            val existing = segmentViews.getOrNull(i)
            if (existing != null && existing.first == seg) {
                i++; continue
            }
            if (existing != null && existing.first::class == seg::class) {
                when (seg) {
                    is MarkdownSegments.Text -> (existing.second as WrappingHtmlPane).setHtml(MarkdownHtml.toHtml(seg.markdown))
                    is MarkdownSegments.Code -> {
                        val view = existing.second as CodeBlockView
                        if (view.language == seg.language) view.update(seg.code) else {
                            replaceFrom(i); continue
                        }
                    }
                }
                segmentViews[i] = seg to existing.second
                i++
                continue
            }
            replaceFrom(i)
            val component: JComponent = when (seg) {
                is MarkdownSegments.Text -> WrappingHtmlPane { FileLinks.open(project, it) }.also { it.setHtml(MarkdownHtml.toHtml(seg.markdown)) }
                is MarkdownSegments.Code -> CodeBlockView(project, seg.language, seg.code)
            }
            segmentPanel.add(component)
            segmentViews += seg to component
            i++
        }
        replaceFrom(segments.size)
        segmentPanel.revalidate()
        segmentPanel.repaint()
    }

    private fun replaceFrom(index: Int) {
        while (segmentViews.size > index) {
            val (_, c) = segmentViews.removeAt(segmentViews.lastIndex)
            segmentPanel.remove(c)
        }
    }

    fun addToolCall(call: ToolCall, description: String): ToolCallView {
        toolViews[call.id]?.let { return it }
        val view = ToolCallView(call, description)
        toolViews[call.id] = view
        toolPanel.add(view)
        toolPanel.revalidate()
        return view
    }

    fun toolView(id: String): ToolCallView? = toolViews[id]

    fun finish(message: ChatMessage) {
        setMarkdown(message.content.orEmpty())
        footer.removeAll()
        if (!message.content.isNullOrBlank()) {
            footer.add(smallButton(AllIcons.Actions.Copy, "Antwort kopieren") {
                CopyPasteManager.getInstance().setContents(StringSelection(message.content))
            })
        }
        if (message.mode == ChatMode.PLAN && message.toolCalls.isEmpty() && !message.content.isNullOrBlank() && onImplementPlan != null) {
            footer.add(JButton("Plan umsetzen", AllIcons.Actions.Execute).apply { addActionListener { onImplementPlan.invoke() } })
        }
        footer.isVisible = footer.componentCount > 0
        revalidate()
    }

    private fun smallButton(icon: javax.swing.Icon, tooltip: String, action: () -> Unit) = JButton(icon).apply {
        toolTipText = tooltip
        isBorderPainted = false
        isContentAreaFilled = false
        isFocusable = false
        addActionListener { action() }
    }
}
