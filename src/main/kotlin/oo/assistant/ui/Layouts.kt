package oo.assistant.ui

import com.intellij.util.ui.ExtendableHTMLViewFactory
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.Shape
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.event.HyperlinkEvent
import javax.swing.text.Element
import javax.swing.text.Position
import javax.swing.text.StyleConstants
import javax.swing.text.View
import javax.swing.text.html.HTML
import javax.swing.text.html.StyleSheet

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
        if (width != null && width > 0 && (c.width != width || !c.isValid)) {
            if (c.width != width) c.setSize(width, c.height.coerceAtLeast(1))
            layoutTree(c)
        }
        return c.preferredSize
    }

    /**
     * Legt [c] samt *aller* Nachfahren für seine aktuelle Breite aus. Eine Ebene reicht nicht: Umbrechender Text
     * tiefer im Baum (z. B. Karte → BorderLayout → Stapel → HTML) hätte sonst noch keine Breite und meldet die
     * Höhe einer einzigen Zeile – die Komponente wird zu niedrig und unten abgeschnitten, bis ein Resize alles
     * neu auslegt. Angezeigte Komponenten werden regulär validiert (nur ungültige Teile, danach gültig).
     */
    private fun layoutTree(c: Component) {
        if (c !is Container) return
        if (c.isDisplayable) {
            c.validate()
            return
        }
        c.doLayout()
        for (child in c.components) if (child.isVisible) layoutTree(child)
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
    /** Stylesheet, mit dem das Editor-Kit gebaut wurde (geteilt, siehe [ChatStyles]). */
    private var styles: StyleSheet? = null

    init {
        installKit()
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        // Markierung bleibt sichtbar, während im Eingabefeld getippt wird (sie geht als Anhang mit)
        caret = KeepSelectionCaret().also { it.blinkRate = caret?.blinkRate ?: 0 }
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        font = ChatTheme.font()
        addHyperlinkListener { e ->
            if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) onLink(e.description ?: e.url?.toString().orEmpty())
        }
    }

    private var lastHtml: String? = null

    /** Höhe für [cachedWidth]; -1 = neu berechnen (Text, Schrift oder Layout geändert). */
    private var cachedWidth = -1
    private var cachedHeight = 0

    /**
     * Wie withWordWrapViewFactory() (Standard-Erweiterungen + WORD_WRAP in derselben Reihenfolge), aber Bilder,
     * Objekte und Formularelemente werden nie dargestellt: Swing würde Bild-URLs sonst selbst nachladen bzw.
     * classid-Klassen instanziieren. Die erste Erweiterung mit Ergebnis gewinnt – daher steht BLOCK_EMBEDDED vorn.
     * Das Chat-Stylesheet ist für alle Ansichten dasselbe und wird nur einmal geparst (nicht je Dokument).
     */
    private fun installKit() {
        val sheet = ChatStyles.sheet()
        styles = sheet
        val ext = ExtendableHTMLViewFactory.Extensions
        editorKit = HTMLEditorKitBuilder().replaceViewFactoryExtensions(
            BLOCK_EMBEDDED,
            ext.ICONS, ext.HIDPI_IMAGES, ext.INLINE_VIEW_EX, ext.WBR_SUPPORT, ext.PARAGRAPH_VIEW_EX,
            ext.LINE_VIEW_EX, ext.BLOCK_VIEW_EX, ext.FORM_VIEW_EX, ext.WORD_WRAP,
        ).withStyleSheet(sheet).build()
    }

    fun setHtml(html: String) {
        // Schriftgröße oder Theme geändert: neues Stylesheet
        val stale = styles !== ChatStyles.sheet()
        if (html == lastHtml && !stale) return
        if (stale) installKit()
        lastHtml = html
        cachedWidth = -1
        text = html
    }

    /**
     * Höhe für die aktuelle Breite. Zwischengespeichert: Die Berechnung legt den ganzen HTML-Baum für eine unendliche
     * Höhe aus (und das Zeichnen danach wieder für die echte) – bei jedem Layout des Chats wäre das für jede Ansicht
     * auf dem Pfad erneut fällig. Text-, Schrift- und Layoutänderungen invalidieren die Komponente und damit den Wert.
     */
    override fun getPreferredSize(): Dimension {
        val w = width
        if (w <= 0) return super.getPreferredSize()
        if (w != cachedWidth) {
            val view = getUI().getRootView(this)
            view.setSize(w.toFloat(), Float.MAX_VALUE)
            val insets = insets
            cachedHeight = view.getPreferredSpan(javax.swing.text.View.Y_AXIS).toInt() + insets.top + insets.bottom
            cachedWidth = w
        }
        return Dimension(w, cachedHeight)
    }

    override fun invalidate() {
        cachedWidth = -1
        super.invalidate()
    }

    override fun setFont(font: java.awt.Font?) {
        cachedWidth = -1
        super.setFont(font)
    }

    private companion object {
        val BLOCKED_TAGS: Set<HTML.Tag> = setOf(HTML.Tag.IMG, HTML.Tag.OBJECT, HTML.Tag.APPLET, HTML.Tag.INPUT, HTML.Tag.SELECT, HTML.Tag.TEXTAREA)

        /** Muss als erste Erweiterung laufen: die erste Erweiterung mit Ergebnis gewinnt. */
        val BLOCK_EMBEDDED: (Element, View) -> View? = { element, _ ->
            val tag = element.attributes.getAttribute(StyleConstants.NameAttribute) as? HTML.Tag
            if (tag != null && tag in BLOCKED_TAGS) EmptyView(element) else null
        }
    }
}

/**
 * Gemeinsames Stylesheet aller Chat-HTML-Ansichten. Früher stand das CSS in jedem Dokument und wurde für jede Ansicht
 * neu geparst; jetzt verweisen alle Dokumente auf dieses eine (neu aufgebaut, sobald sich [ChatTheme.css] ändert,
 * z. B. Schriftgröße oder Theme).
 */
object ChatStyles {
    private var key: List<Any?>? = null
    private var sheet: StyleSheet? = null

    /** Standardregeln der IDE (wie bei einem Editor-Kit ohne eigenes Stylesheet). */
    private val defaults: StyleSheet by lazy { HTMLEditorKitBuilder().build().styleSheet }

    fun sheet(): StyleSheet {
        // Alles, wovon [ChatTheme.css] abhängt – billiger zu prüfen als das CSS jedes Mal neu zu erzeugen
        val current = listOf(
            oo.assistant.settings.AssistantSettings.get().chatFontSize, com.intellij.ui.scale.JBUIScale.scale(1f),
            com.intellij.util.ui.UIUtil.getLabelForeground().rgb, com.intellij.util.ui.UIUtil.getPanelBackground().rgb,
            com.intellij.util.ui.UIUtil.getContextHelpForeground().rgb, JBUI.CurrentTheme.Link.Foreground.ENABLED.rgb,
            com.intellij.util.ui.JBFont.label().family, ChatTheme.editorFontName(),
        )
        sheet?.let { if (current == key) return it }
        return StyleSheet().also {
            it.addStyleSheet(defaults)
            it.addRule(ChatTheme.css())
            key = current
            sheet = it
        }
    }
}

/**
 * Caret, dessen Markierung beim Fokusverlust sichtbar bleibt (Aufheben übernimmt der Chat).
 *
 * Zum Caret gescrollt wird nur, während mit der Maus markiert wird (Auto-Scroll beim Ziehen über den Rand). Sonst
 * würde jede Textänderung den Chat verschieben: [WrappingHtmlPane.setHtml] setzt den Caret neu, und DefaultCaret ruft
 * danach scrollRectToVisible auf – das legt den ganzen Chat neu aus und zieht die Ansicht zur aktualisierten Nachricht
 * (z. B. bei jedem Stream-Update, auch von Sub-Agenten), während der Nutzer woanders liest oder scrollt. Ebenso
 * springt der Chat beim Aufheben einer Markierung nicht zurück zu ihr.
 */
internal class KeepSelectionCaret : javax.swing.text.DefaultCaret() {
    /** Linke Maustaste in dieser Ansicht gedrückt (Markieren läuft). */
    private var selecting = false

    override fun setSelectionVisible(visible: Boolean) = super.setSelectionVisible(true)

    override fun mousePressed(e: java.awt.event.MouseEvent) {
        selecting = javax.swing.SwingUtilities.isLeftMouseButton(e)
        super.mousePressed(e)
    }

    override fun mouseReleased(e: java.awt.event.MouseEvent) {
        super.mouseReleased(e)
        selecting = false
    }

    /** Hebt die Markierung auf (ohne zum Caret zu scrollen, siehe [adjustVisibility]). */
    fun clearSelectionQuietly() {
        if (dot != mark) dot = dot
    }

    override fun adjustVisibility(nloc: java.awt.Rectangle) {
        if (selecting) super.adjustVisibility(nloc)
    }
}

/** Unsichtbare Ansicht ohne Ausdehnung (Ersatz für Bild-, Objekt- und Formular-Ansichten). */
private class EmptyView(element: Element) : View(element) {
    override fun getPreferredSpan(axis: Int): Float = 0f

    override fun paint(g: Graphics?, allocation: Shape?) {}

    override fun modelToView(pos: Int, a: Shape?, b: Position.Bias?): Shape {
        val r = a?.bounds ?: Rectangle()
        return Rectangle(r.x, r.y, 0, r.height)
    }

    override fun viewToModel(x: Float, y: Float, a: Shape?, biasReturn: Array<Position.Bias>?): Int {
        if (biasReturn != null && biasReturn.isNotEmpty()) biasReturn[0] = Position.Bias.Forward
        return startOffset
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
