package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import oo.assistant.chat.ChatMode
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Startansicht eines leeren Chats: Begrüßung, Einrichtungshinweis (nur wenn URL/Key fehlen),
 * wählbare Modi, Prompt-Vorschläge zum aktuellen Modus und kurze Tipps.
 */
class WelcomeView(
    private val projectName: String,
    mode: ChatMode,
    /** `null` = Zugangsdaten noch nicht geladen (kein Hinweis), `false` = URL oder Key fehlen. */
    configured: Boolean?,
    private val onOpenSettings: () -> Unit,
    private val onModeSelected: (ChatMode) -> Unit,
    private val onPrompt: (String) -> Unit,
) : JPanel(StackLayout(JBUI.scale(ChatTheme.GAP + 6))) {

    private var mode: ChatMode = mode
    private var configured: Boolean? = configured

    private val setupHolder = JPanel(BorderLayout()).apply { isOpaque = false }
    private val modeCards = LinkedHashMap<ChatMode, ModeCard>()
    private val suggestions = JPanel(WrapLayout(JBUI.scale(6), JBUI.scale(6))).apply { isOpaque = false }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(ChatTheme.OUTER, 0)
        add(header())
        add(setupHolder)
        add(section("Modus", JPanel(StackLayout(JBUI.scale(6))).apply {
            isOpaque = false
            for (m in ChatMode.entries) add(ModeCard(m).also { modeCards[m] = it })
        }))
        add(section("Loslegen", suggestions))
        add(section("Tipps", tips()))
        update()
    }

    fun setMode(mode: ChatMode) {
        if (this.mode == mode) return
        this.mode = mode
        update()
    }

    fun setConfigured(configured: Boolean?) {
        if (this.configured == configured) return
        this.configured = configured
        update()
    }

    private fun update() {
        setupHolder.removeAll()
        setupHolder.isVisible = configured == false
        if (configured == false) setupHolder.add(setupCard(), BorderLayout.CENTER)
        modeCards.forEach { (m, card) -> card.selected = m == mode }
        suggestions.removeAll()
        for (prompt in SUGGESTIONS.getValue(mode)) suggestions.add(SuggestionChip(prompt))
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
    }

    // ------------------------------------------------------------------ Bausteine

    private fun header(): JPanel = JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
        isOpaque = false
        val badge = RoundedPanel(BorderLayout(), ChatTheme.RADIUS + 2, ChatTheme.surface(2)).apply {
            border = JBUI.Borders.empty(8)
            add(JBLabel(IconUtil.scale(AssistantIcons.Assistant, this, 2f)), BorderLayout.CENTER)
        }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(badge, BorderLayout.NORTH)
        }, BorderLayout.WEST)
        add(JPanel(StackLayout(JBUI.scale(2))).apply {
            isOpaque = false
            add(JBLabel("OO Assistant").apply { font = ChatTheme.boldFont().deriveFont(ChatTheme.fontSize() * 1.35f) })
            add(text("Dein KI-Assistent für $projectName – fragen, planen und umsetzen, direkt im Projekt.", ChatTheme.muted))
        }, BorderLayout.CENTER)
    }

    private fun setupCard(): JComponent =
        RoundedPanel(BorderLayout(JBUI.scale(10), 0), ChatTheme.RADIUS, JBColor(0xFFF4D6, 0x3B3626)).apply {
            border = JBUI.Borders.empty(ChatTheme.PAD_V + 2, ChatTheme.PAD_H)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JBLabel(AllIcons.General.Warning), BorderLayout.NORTH)
            }, BorderLayout.WEST)
            add(JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))).apply {
                isOpaque = false
                add(JBLabel("Verbindung einrichten").apply { font = ChatTheme.boldFont() })
                add(text("Trage LiteLLM-URL und API-Key unter Einstellungen › Tools › OO Assistant ein, um loszulegen.", small = true))
                add(JPanel(HorizontalLayout(0)).apply {
                    isOpaque = false
                    add(FlatButton("Einstellungen öffnen", AllIcons.General.Settings, surface = 1, filled = true) { onOpenSettings() })
                })
            }, BorderLayout.CENTER)
        }

    private fun section(title: String, content: JComponent): JPanel = JPanel(StackLayout(JBUI.scale(8))).apply {
        isOpaque = false
        add(JBLabel(title.uppercase()).apply {
            font = ChatTheme.smallFont().deriveFont(Font.BOLD)
            foreground = ChatTheme.muted
        })
        add(content)
    }

    private fun tips(): JPanel = JPanel(StackLayout(JBUI.scale(6))).apply {
        isOpaque = false
        for ((icon, tip) in TIPS) {
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(JBLabel(icon), BorderLayout.NORTH)
                }, BorderLayout.WEST)
                add(text(tip, ChatTheme.muted, small = true), BorderLayout.CENTER)
            })
        }
    }

    /** Umbrechender, nicht markierbarer Text (geht nicht als Chat-Markierung mit). */
    private fun text(value: String, color: Color = ChatTheme.foreground, small: Boolean = false): WrappingHtmlPane =
        WrappingHtmlPane().apply {
            isFocusable = false
            highlighter = null
            val size = "%.1fpt".format(java.util.Locale.ROOT, (if (small) ChatTheme.smallFont() else ChatTheme.font()).size2D)
            setHtml(MarkdownHtml.plain(value)
                .replace("<body>", "<body style=\"color: ${ColorUtil.toHtmlColor(color)}; font-size: $size\">")
                // Einzeiliger Text: kein Absatzabstand unten
                .replace("<p class=\"first\">", "<p class=\"first\" style=\"margin-bottom: 0\">"))
        }

    /** Klick und Hover für eine Komponente samt aller Kinder (Hover bleibt beim Wechsel auf ein Kind bestehen). */
    private fun JComponent.clickable(onHover: (Boolean) -> Unit, action: () -> Unit) {
        val root = this
        val listener = object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && root.getMousePosition(true) != null) action()
            }

            override fun mouseEntered(e: MouseEvent) = onHover(true)
            override fun mouseExited(e: MouseEvent) = onHover(root.getMousePosition(true) != null)
        }
        fun attach(c: JComponent) {
            c.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            c.addMouseListener(listener)
            for (child in c.components) (child as? JComponent)?.let(::attach)
        }
        attach(this)
    }

    /** Auswählbare Karte je Modus; der aktive Modus ist hervorgehoben. */
    private inner class ModeCard(mode: ChatMode) : RoundedPanel(BorderLayout(JBUI.scale(10), 0), ChatTheme.RADIUS, ChatTheme.surface(1)) {
        private var hover = false
        private val check = JBLabel(AllIcons.Actions.Checked)

        var selected = false
            set(value) {
                field = value
                check.isVisible = value
                paintState()
            }

        init {
            border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H)
            val (icon, description) = MODES.getValue(mode)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JBLabel(icon).apply { border = JBUI.Borders.emptyTop(1) }, BorderLayout.NORTH)
            }, BorderLayout.WEST)
            add(JPanel(StackLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(JBLabel(mode.label).apply { font = ChatTheme.boldFont() })
                add(text(description, ChatTheme.muted, small = true))
            }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(check, BorderLayout.NORTH)
            }, BorderLayout.EAST)
            toolTipText = "Modus „${mode.label}“ verwenden"
            clickable({ hover = it; paintState() }) { onModeSelected(mode) }
            paintState()
        }

        private fun paintState() {
            fill = ChatTheme.surface(if (selected || hover) 2 else 1)
            line = if (selected) ChatTheme.focusBorder else null
            repaint()
        }
    }

    /** Vorschlag als Chip: übernimmt den Text in das Eingabefeld (ohne zu senden). */
    private inner class SuggestionChip(prompt: String) : RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS, ChatTheme.surface(1)) {
        init {
            line = ChatTheme.cardBorder
            border = JBUI.Borders.empty(5, 10)
            add(JBLabel(prompt, AllIcons.Actions.IntentionBulbGrey, JBLabel.LEFT).apply {
                font = ChatTheme.smallFont()
                iconTextGap = JBUI.scale(6)
            }, BorderLayout.CENTER)
            toolTipText = "In das Eingabefeld übernehmen"
            clickable({ fill = ChatTheme.surface(if (it) 2 else 1); repaint() }) { onPrompt(prompt) }
        }
    }

    private companion object {
        val MODES: Map<ChatMode, Pair<Icon, String>> = mapOf(
            ChatMode.ASK to (AllIcons.Actions.Help to "Fragen zum Code beantworten – liest nur, ändert nichts."),
            ChatMode.PLAN to (AllIcons.Actions.ListFiles to "Einen Umsetzungsplan erarbeiten, der sich danach mit einem Klick umsetzen lässt."),
            ChatMode.CODE to (AllIcons.Actions.Edit to "Änderungen direkt umsetzen – jede Datei landet zuerst im Review."),
            ChatMode.ANALYZE to (AllIcons.Actions.Find to "Einen Ablauf gründlich prüfen: Sub-Agenten untersuchen Teilbereiche, am Ende steht ein Bericht."),
            ChatMode.ORCHESTRATE to (AllIcons.Actions.Execute to "Größere Änderungen aufteilen: Sub-Agenten setzen Teilbereiche um, der Orchestrator prüft und räumt auf – alles landet im Review."),
        )

        val SUGGESTIONS: Map<ChatMode, List<String>> = mapOf(
            ChatMode.ASK to listOf(
                "Erkläre die Architektur dieses Projekts",
                "Was macht die aktuelle Datei?",
                "Wo könnten in der aktuellen Datei Bugs stecken?",
            ),
            ChatMode.PLAN to listOf(
                "Plane ein neues Feature: ",
                "Wie lässt sich die aktuelle Datei sinnvoll refaktorieren?",
                "Plane Tests für die aktuelle Datei",
            ),
            ChatMode.CODE to listOf(
                "Schreibe Tests für die aktuelle Datei",
                "Ergänze fehlende Dokumentationskommentare",
                "Behebe die Warnungen in der aktuellen Datei",
            ),
            ChatMode.ORCHESTRATE to listOf(
                "Setze das Feature um: ",
                "Migriere alle Controller auf die neue Rechteprüfung",
                "Nutze Sonnet für die Umsetzung und prüfe fertige Teile mit Haiku: ",
            ),
            ChatMode.ANALYZE to listOf(
                "Analysiere den Checkout-Prozess auf Schwachstellen und Lücken",
                "Prüfe die Rechteprüfung aller Controller",
                "Analysiere die Architektur des Moduls: ",
            ),
        )

        val TIPS: List<Pair<Icon, String>> = listOf(
            AllIcons.General.Add to "Mit @ oder + Dateien, Ordner und weiteren Kontext anhängen.",
            AllIcons.Actions.Selectall to "Markierter Code im Editor oder im Chat geht automatisch mit.",
            AllIcons.Actions.Edit to "Frühere Nachrichten lassen sich bearbeiten oder als neuen Chat forken.",
            AllIcons.Actions.Lightning to "/ zeigt Befehle wie /explain, /tests oder /review – eigene Prompts in .oo-assistant/prompts/.",
            AllIcons.Actions.IntentionBulb to "Alt+Enter auf einer Fehlermeldung: „Mit OO Assistant beheben“.",
            AllIcons.Actions.EditSource to "Strg+\\ im Editor: Anweisung eingeben, der Vorschlag erscheint direkt im Code.",
            AllIcons.FileTypes.Image to "Screenshots mit Strg+V ins Eingabefeld einfügen (Modell mit Bildunterstützung).",
            AllIcons.Actions.Collapseall to "/compact fasst lange Chats zusammen und schafft Platz im Kontext.",
        )
    }
}
