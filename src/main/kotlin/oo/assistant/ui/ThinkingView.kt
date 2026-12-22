package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import oo.assistant.chat.Durations
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LinearGradientPaint
import java.awt.RenderingHints
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer

/**
 * Text mit „Shimmer“: Ein heller Lichtstreifen wandert von links nach rechts über den Text, solange [active] ist.
 * Inaktiv wird der Text ruhig in [base] gezeichnet; der Timer läuft nur aktiv und sichtbar.
 */
class ShimmerLabel(text: String) : JComponent() {
    var text: String = text
        set(value) {
            if (field == value) return
            field = value
            revalidate()
            repaint()
        }

    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updateTimer()
            repaint()
        }

    var base: Color = ChatTheme.muted
    var highlight: Color = ChatTheme.foreground

    private val timer = Timer(FRAME_MS) { if (isShowing) repaint() }

    init {
        isOpaque = false
        font = ChatTheme.smallFont()
    }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font)
        val insets = insets
        return Dimension(fm.stringWidth(text) + insets.left + insets.right, fm.height + insets.top + insets.bottom)
    }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun addNotify() {
        super.addNotify()
        updateTimer()
    }

    override fun removeNotify() {
        timer.stop()
        super.removeNotify()
    }

    private fun updateTimer() {
        if (active && isDisplayable) timer.start() else timer.stop()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.font = font
            val fm = g2.fontMetrics
            val x = insets.left
            val y = insets.top + (height - insets.top - insets.bottom - fm.height) / 2 + fm.ascent
            val textWidth = fm.stringWidth(text)
            if (!active || textWidth <= 0) {
                g2.color = base
            } else {
                // Streifen so breit wie ein Drittel des Texts, läuft samt Ein- und Auslauf über die volle Breite
                val band = maxOf(textWidth / 3f, JBUI.scale(24).toFloat())
                val phase = (System.currentTimeMillis() % PERIOD_MS) / PERIOD_MS.toFloat()
                val center = x - band + phase * (textWidth + 2 * band)
                val transparentEdge = base
                g2.paint = LinearGradientPaint(
                    center - band, 0f, center + band, 0f,
                    floatArrayOf(0f, 0.5f, 1f),
                    arrayOf(transparentEdge, highlight, transparentEdge),
                    java.awt.MultipleGradientPaint.CycleMethod.NO_CYCLE,
                )
            }
            g2.drawString(text, x, y)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val FRAME_MS = 33
        const val PERIOD_MS = 1600L
    }
}

/**
 * Gedankengang des Modells als einklappbarer Abschnitt (wie eine Tool-Karte): Kopfzeile „Thinking“ – während das
 * Modell nachdenkt mit Shimmer –, aufgeklappt der Gedankengang als Markdown in gedämpfter Farbe.
 * Der Inhalt entsteht erst beim ersten Aufklappen.
 */
class ThinkingView(private val project: Project) :
    RoundedPanel(StackLayout(0), ChatTheme.RADIUS, ChatTheme.cardBackground), MessageSource {

    /** Markierungen im Gedankengang gehören nicht zum Text der Antwort – Zeilenangaben wären irreführend. */
    override val sourceText: String? get() = null

    private val chevron = JBLabel(AllIcons.General.ChevronRight)
    private val label = ShimmerLabel(TITLE)
    private val duration = plainLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val header = RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS, fill = null)
    private val body = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(0, ChatTheme.PAD_H - 2 + 16 + 6, ChatTheme.PAD_V, ChatTheme.PAD_H)
    }
    private var pane: WrappingHtmlPane? = null
    private var text: String = ""
    private var expanded = false

    init {
        isVisible = false
        header.border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H - 2, ChatTheme.PAD_V - 2, ChatTheme.PAD_H)
        header.add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
            isOpaque = false
            add(chevron)
            add(label)
        }, BorderLayout.WEST)
        header.add(duration, BorderLayout.EAST)
        header.onClick(onHover = { header.fill = if (it) ChatTheme.surface(2) else null; header.repaint() }) { toggle() }
        header.toolTipText = "Gedankengang des Modells ein-/ausblenden"
        add(header)
        add(body)
    }

    /** Laufender Stream: Gedankengang bisher; [thinking] = das Modell denkt noch nach (Shimmer). */
    fun update(reasoning: String, thinking: Boolean) {
        isVisible = true
        val changed = reasoning != text || (reasoning.isBlank() && thinking != label.active)
        label.active = thinking
        text = reasoning
        if (changed) pane?.let { render(it) }
    }

    /** Fertige Nachricht: Gedankengang und Dauer des Nachdenkens (null = unbekannt). */
    fun finish(reasoning: String?, durationMs: Long?) {
        update(reasoning.orEmpty(), thinking = false)
        duration.text = durationMs?.let { Durations.format(it) }.orEmpty()
        duration.toolTipText = durationMs?.let { "Dauer des Nachdenkens" }
    }

    /** Shimmer beenden (Lauf beendet oder abgebrochen). */
    fun stop() = update(text, thinking = false)

    val isThinking: Boolean get() = label.active

    internal fun toggle() {
        expanded = !expanded
        if (expanded && pane == null) {
            pane = WrappingHtmlPane { FileLinks.open(project, it) }.also {
                render(it)
                body.add(it, BorderLayout.CENTER)
            }
        }
        body.isVisible = expanded
        chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
        (parent?.parent as? JComponent)?.revalidate()
    }

    private fun render(pane: WrappingHtmlPane) {
        val color = ColorUtil.toHtmlColor(ChatTheme.muted)
        val html = if (text.isBlank()) {
            MarkdownHtml.plain(if (isThinking) "Noch kein Gedankengang übermittelt …" else "Das Modell hat seinen Gedankengang nicht übermittelt.")
        } else {
            MarkdownHtml.toHtml(text)
        }
        pane.setHtml(html.replaceFirst("<body>", "<body style=\"color: $color\">"))
        revalidate()
        repaint()
    }

    companion object {
        const val TITLE = "Thinking"
    }
}
