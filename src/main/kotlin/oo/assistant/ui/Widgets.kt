package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.SwingConstants

/**
 * Flacher Button: kein eigener Hintergrund, beim Hover färbt sich der Hintergrund eine Ebene über [surface] ein.
 * [filled] = dauerhaft eine Ebene höher (für hervorgehobene Aktionen), Hover dann zwei Ebenen.
 */
open class FlatButton(
    text: String = "",
    icon: Icon? = null,
    tooltip: String? = null,
    var surface: Int = 0,
    private val filled: Boolean = false,
    compact: Boolean = false,
    private val action: () -> Unit = {},
) : JBLabel(text, icon, SwingConstants.LEFT) {
    private var hover = false

    /** Hervorhebung wie beim Hover, z. B. solange ein zugehöriges Popup offen ist. */
    var active = false
        set(value) {
            field = value
            repaint()
        }

    init {
        isOpaque = false
        toolTipText = tooltip
        iconTextGap = JBUI.scale(4)
        font = ChatTheme.smallFont()
        border = when {
            text.isEmpty() && compact -> JBUI.Borders.empty(2)
            text.isEmpty() -> JBUI.Borders.empty(4)
            else -> JBUI.Borders.empty(4, 8)
        }
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hover = true; repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hover = false; repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && isEnabled && contains(e.point)) onClick()
            }
        })
    }

    protected open fun onClick() = action()

    override fun setEnabled(enabled: Boolean) {
        val changed = enabled != isEnabled
        super.setEnabled(enabled)
        cursor = Cursor.getPredefinedCursor(if (enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
        // Die bevorzugte Größe hängt vom Zustand ab (Icon bzw. Disabled-Icon), Swing legt dabei aber nicht neu aus
        if (changed) revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val level = when {
            isEnabled && (hover || active) -> surface + if (filled) 2 else 1
            filled -> surface + 1
            else -> -1
        }
        if (level >= 0) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = ChatTheme.surface(level)
                val arc = JBUI.scale(ChatTheme.RADIUS_SMALL * 2).toFloat()
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }
}

/**
 * Auswahl-Button (Text + Pfeil). Das Popup markiert die aktuelle Option mit einem Häkchen.
 * Bei vielen Einträgen gibt es einen Suchfilter (einfach lostippen).
 */
class SelectorButton<T : Any>(
    initial: T?,
    private val placeholder: String,
    private val items: () -> List<T>,
    private val label: (T) -> String = { it.toString() },
    private val description: (T) -> String? = { null },
    private val emptyText: String = "Keine Einträge",
    surface: Int = 0,
    /** Icon rechtsbündig am Ende jedes Eintrags (z. B. Preisklasse eines Modells); null = keins. */
    private val trailingIcon: (T) -> Icon? = { null },
    /** Tooltip eines Eintrags (z. B. Preise); null = keiner. */
    private val itemTooltip: (T) -> String? = { null },
    private val onSelect: (T) -> Unit,
) : FlatButton(icon = AllIcons.General.ChevronDown, surface = surface) {

    var selected: T? = initial
        set(value) {
            field = value
            text = value?.let(label) ?: placeholder
        }

    init {
        horizontalTextPosition = SwingConstants.LEFT
        text = initial?.let(label) ?: placeholder
    }

    override fun onClick() {
        val list = items()
        val popup: JBPopup = if (list.isEmpty()) {
            JBPopupFactory.getInstance().createMessage(emptyText)
        } else {
            // Icon am rechten Rand direkt im Renderer zeichnen: ein umschließendes Panel würde die Selektions-
            // darstellung der Popup-Liste (abgerundete Markierung nur der gewählten Zeile) aushebeln
            val renderer = object : ColoredListCellRenderer<T>() {
                private var trailing: Icon? = null

                override fun customizeCellRenderer(list: JList<out T>, value: T, index: Int, isSel: Boolean, hasFocus: Boolean) {
                    icon = if (value == selected) AllIcons.Actions.Checked else EmptyIcon.ICON_16
                    iconTextGap = JBUI.scale(6)
                    append(label(value))
                    description(value)?.let { append("   $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    trailing = trailingIcon(value)
                    toolTipText = itemTooltip(value)
                }

                override fun getPreferredSize(): java.awt.Dimension = super.getPreferredSize().also { size ->
                    trailing?.let { size.width += it.iconWidth + JBUI.scale(TRAILING_GAP + TRAILING_PAD) }
                }

                override fun paintComponent(g: Graphics) {
                    super.paintComponent(g)
                    val icon = trailing ?: return
                    icon.paintIcon(this, g, width - insets.right - icon.iconWidth - JBUI.scale(TRAILING_PAD), (height - icon.iconHeight) / 2)
                }
            }
            val builder = JBPopupFactory.getInstance().createPopupChooserBuilder(list)
                .setRenderer(renderer)
                .setItemChosenCallback { chosen ->
                    selected = chosen
                    onSelect(chosen)
                }
                .setRequestFocus(true)
            selected?.let { builder.setSelectedValue(it, true) }
            if (list.size > 8) builder.setNamerForFiltering(label)
            builder.createPopup()
        }
        active = true
        popup.addListener(object : com.intellij.openapi.ui.popup.JBPopupListener {
            override fun onClosed(event: com.intellij.openapi.ui.popup.LightweightWindowEvent) {
                active = false
            }
        })
        showAbove(popup, this)
    }
}

/** Abstand des rechtsbündigen Icons zum Text bzw. zum rechten Rand der Zeile. */
private const val TRAILING_GAP = 12
private const val TRAILING_PAD = 6

/** Zeigt ein Popup oberhalb der Komponente (der Chat-Eingabebereich liegt am unteren Rand). */
fun showAbove(popup: JBPopup, anchor: JComponent) {
    val height = popup.content.preferredSize.height
    popup.show(RelativePoint(anchor, Point(0, -height - JBUI.scale(4))))
}

/**
 * Geld-Icon (Münze mit Dollarzeichen) in der Farbe der Preisklasse eines Modells; [tier] null = Preis unbekannt (grau).
 */
class CostIcon(private val tier: oo.assistant.llm.CostTier?) : Icon {
    override fun getIconWidth(): Int = JBUI.scale(16)
    override fun getIconHeight(): Int = JBUI.scale(16)

    override fun paintIcon(c: java.awt.Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val size = iconWidth.toFloat()
            val inset = size * 0.09f
            val d = size - 2 * inset
            val color = color(tier)
            g2.color = color
            g2.fill(java.awt.geom.Ellipse2D.Float(x + inset, y + inset, d, d))
            // Dunklerer Rand wie bei einer Münze
            g2.color = com.intellij.ui.ColorUtil.darker(color, 1)
            g2.stroke = java.awt.BasicStroke(size / 16f)
            g2.draw(java.awt.geom.Ellipse2D.Float(x + inset, y + inset, d, d))
            g2.color = java.awt.Color.WHITE
            g2.font = JBUI.Fonts.label().deriveFont(java.awt.Font.BOLD, size * 0.62f)
            val fm = g2.fontMetrics
            val text = "$"
            val tx = x + (size - fm.stringWidth(text)) / 2f
            val ty = y + (size - fm.height) / 2f + fm.ascent
            g2.drawString(text, tx, ty)
        } finally {
            g2.dispose()
        }
    }

    companion object {
        private val GREEN = com.intellij.ui.JBColor(0x3E9E4C, 0x57A863)
        private val ORANGE = com.intellij.ui.JBColor(0xE08A00, 0xD9932E)
        private val RED = com.intellij.ui.JBColor(0xD6393F, 0xD95B5B)
        private val GRAY = com.intellij.ui.JBColor(0x9AA0A6, 0x6F737A)

        fun color(tier: oo.assistant.llm.CostTier?): java.awt.Color = when (tier) {
            oo.assistant.llm.CostTier.LOW -> GREEN
            oo.assistant.llm.CostTier.MEDIUM -> ORANGE
            oo.assistant.llm.CostTier.HIGH -> RED
            null -> GRAY
        }

        private val cache = java.util.EnumMap<oo.assistant.llm.CostTier, CostIcon>(oo.assistant.llm.CostTier::class.java)
        private val unknown = CostIcon(null)

        fun of(tier: oo.assistant.llm.CostTier?): CostIcon = if (tier == null) unknown else cache.getOrPut(tier) { CostIcon(tier) }
    }
}
