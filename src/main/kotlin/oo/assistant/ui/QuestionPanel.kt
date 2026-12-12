package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import oo.assistant.chat.PendingQuestion
import oo.assistant.chat.QuestionAnswer
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.UserQuestion
import oo.assistant.chat.UserQuestions
import oo.assistant.tools.ToolResult
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.util.Locale
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.text.JTextComponent

/**
 * Offene Rückfrage im Eingabebereich (oberhalb des Textfelds, wie in T3 Code):
 * Stichwort, Frage, Optionen mit Tastenkürzeln 1–n. Das Textfeld darunter dient als eigene Antwort.
 * Bei mehreren Fragen wird nacheinander gefragt („Weiter“ / „Zurück“), die letzte Frage sendet alle Antworten.
 */
class QuestionPanel(
    val pending: PendingQuestion,
    private val input: JTextComponent,
    /** Beschriftung/Zustand des Senden-Buttons aktualisieren. */
    private val onChanged: () -> Unit,
    private val onAnswer: (QuestionResponse) -> Unit,
) : JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))) {

    private val questions = pending.questions
    private val selections = Array(questions.size) { linkedSetOf<Int>() }
    private val customs = Array(questions.size) { "" }
    private var collapsed = false
    private var answered = false

    var index = 0
        private set

    /** Stichwort stammt vom Modell – nie als HTML interpretieren. */
    private val headerLabel = plainLabel().apply { foreground = ChatTheme.muted }
    private val backButton = FlatButton(icon = AllIcons.General.ChevronLeft, tooltip = "Vorherige Frage", surface = 1, compact = true) { back() }
    private val collapseButton = FlatButton(icon = AllIcons.General.ChevronDown, tooltip = "Optionen einklappen", surface = 1, compact = true) { toggleCollapsed() }
    private val skipButton = FlatButton("Überspringen", tooltip = "Ohne Antwort fortfahren – das Modell trifft eigene Annahmen", surface = 1) { skip() }
    private val questionText = WrappingHtmlPane()
    private val hint = JBLabel().apply { foreground = ChatTheme.muted }
    private val optionList = JPanel(StackLayout(JBUI.scale(2))).apply { isOpaque = false }
    private val rows = mutableListOf<OptionRow>()

    val isLast: Boolean get() = index == questions.lastIndex

    /** Text des Senden-Buttons. */
    val primaryLabel: String get() = if (isLast) "Antworten" else "Weiter"

    init {
        isOpaque = false
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(ChatTheme.cardBorder),
            JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H - ROW_PAD, ChatTheme.PAD_V, ChatTheme.PAD_H - ROW_PAD),
        )
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(ROW_PAD)
            add(headerLabel, BorderLayout.CENTER)
            add(JPanel(HorizontalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(backButton)
                add(skipButton)
                add(collapseButton)
            }, BorderLayout.EAST)
        }
        add(header)
        add(questionText.apply { border = JBUI.Borders.empty(0, ROW_PAD) })
        add(hint.apply { border = JBUI.Borders.empty(0, ROW_PAD) })
        add(optionList)
        applyFonts()
        show(0)
    }

    fun applyFonts() {
        headerLabel.font = ChatTheme.smallFont()
        hint.font = ChatTheme.smallFont()
        skipButton.font = ChatTheme.smallFont()
        skipButton.foreground = ChatTheme.muted
        questionText.font = ChatTheme.font()
        if (rows.isNotEmpty()) show(index)
    }

    private val current: UserQuestion get() = questions[index]

    private fun show(i: Int) {
        index = i
        val q = current
        headerLabel.text = buildString {
            append(q.header)
            if (questions.size > 1) append("  ·  ").append(i + 1).append(" von ").append(questions.size)
        }
        questionText.setHtml(ChatTheme.document("<div><b>" + StringUtil.escapeXmlEntities(q.question).replace("\n", "<br>") + "</b></div>"))
        hint.text = if (q.multiSelect) "Mehrfachauswahl möglich" else ""
        hint.isVisible = q.multiSelect && !collapsed
        backButton.isVisible = i > 0
        optionList.removeAll()
        rows.clear()
        q.options.forEachIndexed { n, option ->
            val row = OptionRow(n, option.label, option.description, q.multiSelect)
            rows += row
            optionList.add(row)
        }
        optionList.isVisible = !collapsed
        refreshRows()
        onChanged()
        revalidateUp()
    }

    private fun refreshRows() {
        val sel = selections[index]
        rows.forEach { it.setSelected(it.number in sel) }
    }

    /** Auswahl per Klick oder Ziffer. Einfachauswahl springt ohne eigenen Text direkt zur nächsten Frage. */
    fun select(n: Int) {
        if (answered || n !in current.options.indices) return
        val sel = selections[index]
        if (current.multiSelect) {
            if (!sel.remove(n)) sel += n
        } else {
            sel.clear()
            sel += n
        }
        refreshRows()
        onChanged()
        if (!current.multiSelect && !isLast && input.text.isBlank()) proceed()
    }

    /** Ziffer im leeren Eingabefeld wählt eine Option. */
    fun handleDigit(ch: Char): Boolean {
        if (input.text.isNotEmpty() || ch !in '1'..'9') return false
        val n = ch - '1'
        if (n !in current.options.indices) return false
        select(n)
        return true
    }

    fun canProceed(): Boolean = selections[index].isNotEmpty() || input.text.isNotBlank()

    /** „Weiter“ bzw. „Antworten“. Liefert false, wenn für die aktuelle Frage noch nichts gewählt ist. */
    fun proceed(): Boolean {
        if (answered) return true
        if (!canProceed()) return false
        customs[index] = input.text
        if (isLast) submit() else {
            input.text = customs[index + 1]
            show(index + 1)
        }
        return true
    }

    private fun back() {
        if (index == 0) return
        customs[index] = input.text
        input.text = customs[index - 1]
        show(index - 1)
    }

    private fun submit() {
        answered = true
        val answers = questions.indices.map { i ->
            val custom = customs[i].trim().takeIf { it.isNotEmpty() }
            val labels = selections[i].sorted().map { questions[i].options[it].label }
            // Einfachauswahl: eigener Text ersetzt die Option, Mehrfachauswahl: beides
            QuestionAnswer(if (custom != null && !questions[i].multiSelect) emptyList() else labels, custom)
        }
        onAnswer(QuestionResponse.Answered(answers))
    }

    private fun skip() {
        if (answered) return
        answered = true
        onAnswer(QuestionResponse.Skipped)
    }

    private fun toggleCollapsed() {
        collapsed = !collapsed
        collapseButton.icon = if (collapsed) AllIcons.General.ChevronUp else AllIcons.General.ChevronDown
        collapseButton.toolTipText = if (collapsed) "Optionen ausklappen" else "Optionen einklappen"
        optionList.isVisible = !collapsed
        hint.isVisible = current.multiSelect && !collapsed
        revalidateUp()
    }

    private fun revalidateUp() {
        revalidate()
        repaint()
        var p: Component? = parent
        while (p != null && p !is ChatPanel) {
            (p as? JComponent)?.revalidate()
            p = p.parent
        }
    }

    /** Eine Option: Auswahl-Symbol, Text + Beschreibung, Ziffer als Tastenkürzel. */
    private inner class OptionRow(val number: Int, label: String, description: String?, multi: Boolean) :
        RoundedPanel(BorderLayout(JBUI.scale(10), 0), ChatTheme.RADIUS_SMALL, fill = null) {
        private val choice = ChoiceIcon(multi)
        private var hover = false
        private var selected = false

        init {
            border = JBUI.Borders.empty(ROW_PAD - 1, ROW_PAD, ROW_PAD - 1, ROW_PAD)
            val text = WrappingHtmlPane().apply {
                isFocusable = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                setHtml(optionHtml(label, description))
            }
            add(top(JBLabel(choice).apply { border = JBUI.Borders.emptyTop(3) }), BorderLayout.WEST)
            add(text, BorderLayout.CENTER)
            add(top(Badge((number + 1).toString())), BorderLayout.EAST)
            toolTipText = "Taste ${number + 1}"
            onClick(onHover = { hover = it; updateFill() }) { select(number) }
        }

        fun setSelected(value: Boolean) {
            selected = value
            choice.selected = value
            updateFill()
        }

        private fun updateFill() {
            fill = when {
                hover && selected -> ChatTheme.surface(3)
                hover || selected -> ChatTheme.surface(2)
                else -> null
            }
            repaint()
        }
    }

    private fun optionHtml(label: String, description: String?): String {
        val small = "%.1fpt".format(Locale.ROOT, ChatTheme.smallFont().size2D)
        return ChatTheme.document(buildString {
            append("<div><b>").append(StringUtil.escapeXmlEntities(label)).append("</b>")
            if (!description.isNullOrBlank()) {
                append("<br><span style=\"color:").append(ColorUtil.toHtmlColor(ChatTheme.muted)).append("; font-size:").append(small).append("\">")
                append(StringUtil.escapeXmlEntities(description)).append("</span>")
            }
            append("</div>")
        })
    }

    companion object {
        /** Innenabstand der Optionszeilen (Hover-Fläche); Überschrift und Frage sind um denselben Wert eingerückt. */
        private const val ROW_PAD = 6

        private fun top(c: JComponent) = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(c, BorderLayout.NORTH)
        }
    }
}

/** Kleines Kürzel-Kästchen („1“, „2“ …). */
private class Badge(text: String) : RoundedPanel(BorderLayout(), ChatTheme.RADIUS_SMALL - 2, ChatTheme.surface(2)) {
    init {
        border = JBUI.Borders.empty(1, 6)
        add(JBLabel(text).apply {
            font = ChatTheme.smallFont()
            foreground = ChatTheme.muted
        }, BorderLayout.CENTER)
    }
}

/** Radio-Kreis (Einfachauswahl) bzw. Checkbox (Mehrfachauswahl), antialiased und themenabhängig. */
class ChoiceIcon(private val multi: Boolean, var selected: Boolean = false) : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val s = iconWidth.toFloat()
            val inset = JBUI.scale(1).toFloat() + 0.5f
            val size = s - inset * 2
            val shape = if (multi) RoundRectangle2D.Float(x + inset, y + inset, size, size, s * 0.3f, s * 0.3f)
            else Ellipse2D.Float(x + inset, y + inset, size, size)
            if (selected) {
                g2.color = ChatTheme.focusBorder
                g2.fill(shape)
                g2.color = java.awt.Color.WHITE
                if (multi) {
                    g2.stroke = BasicStroke(JBUI.scale(2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    g2.draw(Path2D.Float().apply {
                        moveTo(x + s * 0.28, y + s * 0.52)
                        lineTo(x + s * 0.44, y + s * 0.68)
                        lineTo(x + s * 0.72, y + s * 0.34)
                    })
                } else {
                    val d = s * 0.38f
                    g2.fill(Ellipse2D.Float(x + (s - d) / 2, y + (s - d) / 2, d, d))
                }
            } else {
                g2.color = ChatTheme.muted
                g2.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.4f)
                g2.draw(shape)
            }
        } finally {
            g2.dispose()
        }
    }
}

/**
 * Rückfrage im Verlauf: Fragen und gegebene Antworten (bzw. „Wartet auf Antwort…“, „Übersprungen“).
 */
class QuestionLogView(private val questions: List<UserQuestion>) :
    RoundedPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER)), ChatTheme.RADIUS, ChatTheme.cardBackground) {

    private val status = JBLabel().apply { foreground = ChatTheme.muted }
    private val body = JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER + 2))).apply { isOpaque = false }

    var hasResult = false
        private set

    init {
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H)
        add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel(if (questions.size == 1) "Rückfrage" else "${questions.size} Rückfragen", AllIcons.General.ContextHelp, JBLabel.LEFT).apply {
                font = ChatTheme.smallFont()
                foreground = ChatTheme.muted
                iconTextGap = JBUI.scale(6)
            }, BorderLayout.CENTER)
            add(status.apply { font = ChatTheme.smallFont() }, BorderLayout.EAST)
        })
        add(body)
        render(emptyMap(), "Wartet auf Antwort…")
    }

    fun setResult(result: ToolResult, onlyIfMissing: Boolean = false) {
        if (onlyIfMissing && hasResult) return
        hasResult = true
        val text = result.text
        when {
            result.isError -> render(emptyMap(), if (text.contains("Abgebrochen")) "Abgebrochen" else "Fehler")
            text.contains(UserQuestions.SKIPPED_TEXT) -> render(emptyMap(), "Übersprungen")
            else -> render(UserQuestions.parseAnswers(text), "Beantwortet")
        }
    }

    fun stopRunning() {
        if (!hasResult) render(emptyMap(), "Abgebrochen")
    }

    private fun render(answers: Map<Int, String>, state: String) {
        status.text = state
        body.removeAll()
        val muted = ColorUtil.toHtmlColor(ChatTheme.muted)
        val small = "%.1fpt".format(Locale.ROOT, ChatTheme.smallFont().size2D)
        questions.forEachIndexed { i, q ->
            val html = buildString {
                append("<div><span style=\"color:").append(muted).append("; font-size:").append(small).append("\">")
                append(StringUtil.escapeXmlEntities(q.header)).append("</span><br>")
                append(StringUtil.escapeXmlEntities(q.question))
                answers[i]?.let { a ->
                    append("<br><b>→ ").append(StringUtil.escapeXmlEntities(a).replace("\n", "<br>")).append("</b>")
                }
                append("</div>")
            }
            body.add(WrappingHtmlPane().apply { setHtml(ChatTheme.document(html)) })
        }
        body.revalidate()
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
    }
}
