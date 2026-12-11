package oo.assistant.ui

import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import java.awt.Rectangle
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.event.HyperlinkEvent

/**
 * Vertikaler Stapel: jedes Kind bekommt die volle Breite und seine bevorzugte Höhe *für diese Breite*
 * (wichtig für umbrechenden HTML-Text).
 */
class StackLayout(private val gap: Int = 0) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) {}
    override fun removeLayoutComponent(comp: Component?) {}
    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: Container): Dimension {
        val insets = parent.insets
        val width = (parent.width - insets.left - insets.right).takeIf { parent.width > 0 && it > 0 }
        var height = insets.top + insets.bottom
        var maxWidth = 0
        val visible = parent.components.filter { it.isVisible }
        for ((i, c) in visible.withIndex()) {
            val pref = preferredFor(c, width)
            height += pref.height + if (i > 0) gap else 0
            maxWidth = maxOf(maxWidth, pref.width)
        }
        return Dimension((width ?: maxWidth) + insets.left + insets.right, height)
    }

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val width = parent.width - insets.left - insets.right
        var y = insets.top
        for (c in parent.components.filter { it.isVisible }) {
            val pref = preferredFor(c, width)
            c.setBounds(insets.left, y, width, pref.height)
            y += pref.height + gap
        }
    }

    private fun preferredFor(c: Component, width: Int?): Dimension {
        if (width != null && width > 0 && c.width != width) {
            c.setSize(width, c.height.coerceAtLeast(1))
            if (c is Container) c.doLayout()
        }
        return c.preferredSize
    }
}

/** Panel für Scroll-Panes, das der Viewport-Breite folgt (kein horizontales Scrollen). */
class ScrollablePanel(layout: LayoutManager) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(20)
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height - JBUI.scale(20) else visibleRect.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

/** HTML-Ansicht mit Zeilenumbruch, deren Höhe von der aktuellen Breite abhängt. */
class WrappingHtmlPane(private val onLink: (String) -> Unit = {}) : JEditorPane() {
    init {
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        font = ChatTheme.font()
        addHyperlinkListener { e ->
            if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) onLink(e.description ?: e.url?.toString().orEmpty())
        }
    }

    private var lastHtml: String? = null

    fun setHtml(html: String) {
        if (html == lastHtml) return
        lastHtml = html
        text = html
    }

    override fun getPreferredSize(): Dimension {
        val w = width
        if (w <= 0) return super.getPreferredSize()
        // Höhe für aktuelle Breite berechnen
        val view = getUI().getRootView(this)
        view.setSize(w.toFloat(), Float.MAX_VALUE)
        val h = view.getPreferredSpan(javax.swing.text.View.Y_AXIS).toInt()
        val insets = insets
        return Dimension(w, h + insets.top + insets.bottom)
    }
}

/** Umbrechendes Fluss-Layout ohne führenden Abstand (bündig mit dem übrigen Inhalt). */
class WrapLayout(private val hgap: Int, private val vgap: Int) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) {}
    override fun removeLayoutComponent(comp: Component?) {}
    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: Container): Dimension = arrange(parent, apply = false)

    override fun layoutContainer(parent: Container) {
        arrange(parent, apply = true)
    }

    private fun arrange(parent: Container, apply: Boolean): Dimension {
        val insets = parent.insets
        val available = (parent.width.takeIf { it > 0 } ?: parent.parent?.width?.takeIf { it > 0 } ?: Int.MAX_VALUE) - insets.left - insets.right
        var x = 0
        var y = 0
        var rowHeight = 0
        var maxWidth = 0
        for (c in parent.components.filter { it.isVisible }) {
            val d = c.preferredSize
            if (x > 0 && x + d.width > available) {
                y += rowHeight + vgap
                x = 0
                rowHeight = 0
            }
            if (apply) c.setBounds(insets.left + x, insets.top + y, minOf(d.width, available), d.height)
            x += d.width + hgap
            rowHeight = maxOf(rowHeight, d.height)
            maxWidth = maxOf(maxWidth, x - hgap)
        }
        return Dimension(maxWidth + insets.left + insets.right, y + rowHeight + insets.top + insets.bottom)
    }
}
