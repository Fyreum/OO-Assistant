package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Iconable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import oo.assistant.settings.AssistantSettings
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.nio.file.Path
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Einheitliche Maße, Schriften und Farben des Chat-Fensters.
 * Alle Maße sind unskaliert (werden über [JBUI.scale] an die IDE-Skalierung angepasst).
 */
object ChatTheme {
    /** Außenabstand von Nachrichtenliste, Kopfzeile und Eingabebereich. */
    const val OUTER = 12
    /** Abstand zwischen Nachrichten. */
    const val GAP = 12
    /** Abstand innerhalb einer Nachricht. */
    const val GAP_INNER = 6
    const val PAD_V = 8
    const val PAD_H = 12
    /** Radius für Karten (Tool-Gruppen, Code, Eingabefeld, Chips). */
    const val RADIUS = 10
    /** Radius der eigenen Nachrichten. */
    const val BUBBLE_RADIUS = 16
    /** Radius für Hover-Flächen von Buttons und Listenzeilen. */
    const val RADIUS_SMALL = 6

    private val settings get() = AssistantSettings.get()

    fun fontSize(): Float = JBUIScale.scale(settings.chatFontSize.coerceIn(8, 40).toFloat())
    fun codeFontSize(): Float = JBUIScale.scale(settings.codeFontSize.coerceIn(8, 40).toFloat())

    fun font(): Font = JBFont.label().deriveFont(Font.PLAIN, fontSize())
    fun smallFont(): Font = JBFont.label().deriveFont(Font.PLAIN, (fontSize() - JBUIScale.scale(2f)).coerceAtLeast(JBUIScale.scale(9f)))
    fun boldFont(): Font = font().deriveFont(Font.BOLD)
    fun monoFont(size: Float = codeFontSize()): Font = Font(editorFontName(), Font.PLAIN, 1).deriveFont(size)
    fun editorFontName(): String = EditorColorsManager.getInstance().globalScheme.editorFontName

    val background: Color = JBColor.lazy { UIUtil.getPanelBackground() }
    val foreground: Color = JBColor.lazy { UIUtil.getLabelForeground() }
    val muted: Color = JBColor.lazy { UIUtil.getContextHelpForeground() }
    val error: Color = JBColor(0xC7222D, 0xF07A7A)

    /**
     * Flächen-Ebenen: 0 = Fensterhintergrund, 1 = Karte (Eingabefeld, Tool-Gruppe), 2 = eigene Nachricht / Chip auf Karte,
     * 3 = Chip auf Nachricht. Hover und gefüllte Buttons liegen immer eine Ebene über ihrer Fläche.
     */
    private val surfaces: List<Color> = listOf(JBColor.lazy { UIUtil.getPanelBackground() }) +
        (1..5).map { level -> JBColor.lazy { mix(0.05 * level) } }

    fun surface(level: Int): Color = surfaces[level.coerceIn(0, surfaces.lastIndex)]

    val cardBackground: Color get() = surface(1)
    val bubbleBackground: Color get() = surface(2)
    val chipBackground: Color get() = surface(2)
    val chipOnBubbleBackground: Color get() = surface(3)
    val cardBorder: Color = JBColor.lazy { mix(0.13) }
    val focusBorder: Color = JBColor.lazy { JBUI.CurrentTheme.Focus.focusColor() }
    val codeBackground: Color = JBColor.lazy { EditorColorsManager.getInstance().globalScheme.defaultBackground }
    val inlineCodeBackground: Color = JBColor.lazy { mix(0.11) }
    val link: Color = JBColor.lazy { JBUI.CurrentTheme.Link.Foreground.ENABLED }

    private fun mix(amount: Double): Color = ColorUtil.mix(UIUtil.getPanelBackground(), UIUtil.getLabelForeground(), amount)

    fun scale(value: Int): Int = JBUI.scale(value)

    /** Stylesheet für Markdown-HTML, passend zur eingestellten Schriftgröße. */
    fun css(): String {
        val size = fontSize()
        fun pt(factor: Double) = "%.1fpt".format(java.util.Locale.ROOT, size * factor)
        fun px(v: Int) = "${scale(v)}px"
        val fg = ColorUtil.toHtmlColor(foreground)
        val mutedColor = ColorUtil.toHtmlColor(muted)
        val border = ColorUtil.toHtmlColor(cardBorder)
        val subtle = ColorUtil.toHtmlColor(mix(0.08))
        val tint = ColorUtil.toHtmlColor(mix(0.045))
        val quoteBar = ColorUtil.toHtmlColor(mix(0.28))
        val quoteText = ColorUtil.toHtmlColor(mix(0.85))
        val family = JBFont.label().family
        val mono = editorFontName()
        // Swing-CSS kennt kein border-collapse: Zellen zeichnen nur rechts/unten, die Tabelle oben/links.
        return """
            body { font-family: '$family'; font-size: ${pt(1.0)}; color: $fg; margin: 0; }
            p { margin-top: 0; margin-bottom: ${px(8)}; }
            strong, b { font-weight: bold; }
            em, i { font-style: italic; }
            .user-del, del, s { text-decoration: line-through; }
            h1 { font-size: ${pt(1.4)}; font-weight: bold; margin-top: ${px(16)}; margin-bottom: ${px(8)}; padding-bottom: ${px(4)}; border-bottom: 1px solid $subtle; }
            h2 { font-size: ${pt(1.22)}; font-weight: bold; margin-top: ${px(16)}; margin-bottom: ${px(6)}; }
            h3 { font-size: ${pt(1.08)}; font-weight: bold; margin-top: ${px(12)}; margin-bottom: ${px(4)}; }
            h4, h5, h6 { font-size: ${pt(1.0)}; font-weight: bold; margin-top: ${px(10)}; margin-bottom: ${px(4)}; color: $mutedColor; }
            ul, ol { margin-top: 0; margin-bottom: ${px(8)}; margin-left: ${px(18)}; margin-left-ltr: ${px(18)}; padding-left: 0; }
            li { margin-top: 0; margin-bottom: ${px(3)}; }
            li p { margin-top: 0; margin-bottom: 0; }
            li ul, li ol { margin-top: ${px(3)}; margin-bottom: 0; }
            li.task-list-item { list-style-type: none; }
            .task-done { color: ${ColorUtil.toHtmlColor(link)}; }
            .task-open { color: $mutedColor; }
            ${severityCss()}
            code { font-family: '$mono'; font-size: ${pt(0.9)}; background-color: ${ColorUtil.toHtmlColor(inlineCodeBackground)}; }
            pre { font-family: '$mono'; font-size: ${pt(0.9)}; margin-top: 0; margin-bottom: ${px(8)}; }
            a { color: ${ColorUtil.toHtmlColor(link)}; text-decoration: none; }
            blockquote { margin-top: 0; margin-bottom: ${px(8)}; margin-left: 0; margin-right: 0; padding: ${px(6)} ${px(10)}; border-left: ${px(3)} solid $quoteBar; background-color: $tint; color: $quoteText; }
            blockquote p { margin-bottom: ${px(4)}; }
            table { margin-top: ${px(2)}; margin-bottom: ${px(10)}; border-top: 1px solid $border; border-left: 1px solid $border; }
            th, td { border-right: 1px solid $border; border-bottom: 1px solid $border; padding: ${px(4)} ${px(8)}; text-align: left; vertical-align: top; }
            th { font-weight: bold; background-color: $subtle; }
            tr.intellij-row-even td { background-color: $tint; }
            div.hr { font-size: 1pt; margin-top: ${px(4)}; margin-bottom: ${px(6)}; border-top: 1px solid $border; }
            p.first, h1.first, h2.first, h3.first, h4.first, h5.first, h6.first, ul.first, ol.first, table.first, blockquote.first { margin-top: 0; }
        """.trimIndent()
    }

    /** Schweregrad-Labels in Review-Befunden: Text in der Signalfarbe auf einer leicht getönten Fläche. */
    private val severities = listOf(
        "hoch" to error,
        "mittel" to JBColor(0xB86E00, 0xE0A04A),
        "niedrig" to JBColor(0x2E6BD9, 0x7FA6F0),
        "vorbestehend" to muted,
    )

    private fun severityCss(): String = severities.joinToString("\n") { (level, color) ->
        val tint = ColorUtil.mix(UIUtil.getPanelBackground(), color, 0.18)
        ".sev-$level { font-weight: bold; color: ${ColorUtil.toHtmlColor(color)}; background-color: ${ColorUtil.toHtmlColor(tint)}; }"
    }

    /**
     * Vollständiges HTML-Dokument; das Stylesheet ([css]) liefert die Ansicht ([WrappingHtmlPane], geteilt über
     * [ChatStyles]). Der erste Block bekommt keinen oberen Abstand.
     */
    fun document(bodyHtml: String): String {
        val body = FIRST_BLOCK.replaceFirst(bodyHtml.trimStart(), "<$1 class=\"first\"")
        return "<html><head></head><body>$body</body></html>"
    }

    private val FIRST_BLOCK = Regex("^<(p|h[1-6]|ul|ol|table|blockquote)(?=[ >])")
}

/** Panel mit abgerundeten Ecken (Hintergrund und optional Rahmenlinie, antialiased). */
open class RoundedPanel(
    layout: LayoutManager,
    private val radius: Int = ChatTheme.RADIUS,
    var fill: Color? = ChatTheme.cardBackground,
    var line: Color? = null,
) : JPanel(layout) {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val arc = JBUI.scale(radius * 2).toFloat()
            fill?.let {
                g2.color = it
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
            }
            line?.let {
                g2.color = it
                g2.draw(RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
            }
        } finally {
            g2.dispose()
        }
    }
}

/** Datei-Icons wie im Projektbaum (inkl. PHP-Klassen-, Interface-, Ordner- und Source-Root-Icons). */
object FileIcons {
    fun forPath(project: Project, relativePath: String, isDirectory: Boolean = false): Icon {
        val clean = relativePath.trim().replace('\\', '/').removePrefix("./")
        try {
            val base = project.basePath
            if (base != null && clean.isNotEmpty()) {
                val file = LocalFileSystem.getInstance().findFileByNioFile(Path.of(base).resolve(clean).normalize())
                if (file != null && file.isValid) {
                    return runReadActionBlocking { IconUtil.getIcon(file, Iconable.ICON_FLAG_READ_STATUS, project) }
                }
            }
        } catch (_: Exception) {
            // Fallback unten
        }
        if (isDirectory || clean.endsWith("/")) return AllIcons.Nodes.Folder
        return FileTypeManager.getInstance().getFileTypeByFileName(clean.substringAfterLast('/')).icon ?: AllIcons.FileTypes.Any_type
    }
}

/** Kompakter Chip für Dateianhänge: IDE-Datei-Icon + Name, optional entfernbar. */
class FileChip(
    project: Project,
    path: String,
    label: String,
    isDirectory: Boolean,
    /** Ebene, auf der der Chip liegt (der Chip selbst ist eine Ebene darüber). */
    surfaceLevel: Int = 1,
    onClick: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    suffix: String? = null,
    tooltip: String? = null,
    icon: Icon? = null,
) : RoundedPanel(java.awt.BorderLayout(JBUI.scale(2), 0), ChatTheme.RADIUS - 2, ChatTheme.surface(surfaceLevel + 1)) {
    init {
        border = JBUI.Borders.empty(2, 8, 2, if (onRemove != null) 2 else 8)
        toolTipText = tooltip ?: path
        val html = if (suffix == null) label else
            "<html><nobr>${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(label)}&nbsp;" +
                "<span style=\"color:${ColorUtil.toHtmlColor(ChatTheme.muted)}\">${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(suffix)}</span></nobr></html>"
        val text = JBLabel("", icon ?: FileIcons.forPath(project, path, isDirectory), JBLabel.LEFT).apply {
            // Ohne Zusatz ist der Text ein reiner Dateiname – nie als HTML interpretieren
            if (suffix == null) disableHtml()
            this.text = html
            font = ChatTheme.smallFont()
            iconTextGap = JBUI.scale(4)
        }
        add(text, java.awt.BorderLayout.CENTER)
        if (onRemove != null) {
            add(FlatButton(icon = AllIcons.Actions.Close, tooltip = "Entfernen", surface = surfaceLevel + 1, compact = true, action = onRemove),
                java.awt.BorderLayout.EAST)
        }
        if (onClick != null) {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val listener = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = onClick()
            }
            addMouseListener(listener)
            text.addMouseListener(listener)
        }
    }
}

/**
 * Swing interpretiert Label-Texte, die mit `<html>` beginnen, als HTML (inkl. nachgeladener Bilder).
 * Für Texte aus Modellantworten, Tool-Ergebnissen oder Fehlermeldungen abschalten – vor dem Setzen des Texts.
 */
fun <T : JComponent> T.disableHtml(): T = apply { putClientProperty("html.disable", true) }

/** Label, das seinen Text immer wörtlich anzeigt (für Fremdtexte wie Chat-Titel, Rückfragen, Fehlermeldungen). */
fun plainLabel(text: String = "", icon: Icon? = null): JBLabel = JBLabel().disableHtml().apply {
    this.icon = icon
    this.text = text
}

/**
 * Für Stellen ohne `html.disable` (Tooltips, Listen-Renderer): verhindert, dass ein Fremdtext als HTML gilt
 * (Swing prüft nur, ob der Text mit `<html>` beginnt).
 */
fun noHtml(text: String): String =
    if (text.trimStart().startsWith("<html", ignoreCase = true)) ZERO_WIDTH_SPACE + text.trimStart() else text

private val ZERO_WIDTH_SPACE = Char(0x200B).toString()

/** Flacher Icon-Button (Hintergrund-Hover statt Rahmen). */
fun iconButton(icon: Icon, tooltip: String, surface: Int = 0, action: () -> Unit): FlatButton =
    FlatButton(icon = icon, tooltip = tooltip, surface = surface, action = action)

/** Setzt Hand-Cursor und Klick-Aktion auf eine Komponente und alle Kinder. */
fun JComponent.onClick(onHover: ((Boolean) -> Unit)? = null, action: () -> Unit) {
    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    val listener = object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) {
            if (e.button == MouseEvent.BUTTON1) action()
        }

        override fun mouseEntered(e: MouseEvent) {
            onHover?.invoke(true)
        }

        override fun mouseExited(e: MouseEvent) {
            onHover?.invoke(false)
        }
    }
    addMouseListener(listener)
    for (c in components) (c as? JComponent)?.addMouseListener(listener)
}
