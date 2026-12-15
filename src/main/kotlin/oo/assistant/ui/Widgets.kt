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
            val builder = JBPopupFactory.getInstance().createPopupChooserBuilder(list)
                .setRenderer(object : ColoredListCellRenderer<T>() {
                    override fun customizeCellRenderer(list: JList<out T>, value: T, index: Int, isSel: Boolean, hasFocus: Boolean) {
                        icon = if (value == selected) AllIcons.Actions.Checked else EmptyIcon.ICON_16
                        iconTextGap = JBUI.scale(6)
                        append(label(value))
                        description(value)?.let { append("   $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    }
                })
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

/** Zeigt ein Popup oberhalb der Komponente (der Chat-Eingabebereich liegt am unteren Rand). */
fun showAbove(popup: JBPopup, anchor: JComponent) {
    val height = popup.content.preferredSize.height
    popup.show(RelativePoint(anchor, Point(0, -height - JBUI.scale(4))))
}
