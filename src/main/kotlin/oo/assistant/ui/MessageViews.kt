package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.Compaction
import oo.assistant.llm.ThinkingPhase
import oo.assistant.llm.ToolCall
import oo.assistant.tools.ToolResult
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.datatransfer.StringSelection
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Nachricht mit Quelltext (Markdown bzw. Nutzertext) – Bezug für Zeilenangaben von Markierungen im Chat. */
interface MessageSource {
    /** null = Markierungen ohne Zeilenangabe. */
    val sourceText: String?
}

/**
 * Eigene Nachricht: abgerundete, leicht abgesetzte Fläche. Beim Überfahren erscheinen rechts oben
 * „Bearbeiten“ und „Fork“ (sofern [canAct] gerade erlaubt, z. B. nicht während eines Laufs).
 */
class UserMessageView(
    project: Project,
    text: String,
    attachments: List<AttachmentRef>,
    mode: ChatMode?,
    onEdit: (() -> Unit)? = null,
    onFork: (() -> Unit)? = null,
    private val canAct: () -> Boolean = { true },
) : RoundedPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER)), ChatTheme.BUBBLE_RADIUS, ChatTheme.bubbleBackground), MessageSource {

    override val sourceText: String = text

    /** Platz bleibt reserviert, damit das Ein-/Ausblenden der Buttons die Höhe nicht verändert. */
    private val actions = object : JPanel(HorizontalLayout(JBUI.scale(2))) {
        var reserved: Dimension? = null
        override fun getPreferredSize(): Dimension = reserved ?: super.getPreferredSize()
    }.apply { isOpaque = false }

    private val hover = object : MouseAdapter() {
        override fun mouseEntered(e: MouseEvent) = showActions(canAct())

        override fun mouseExited(e: MouseEvent) {
            // Wechsel auf ein Kind löst ebenfalls „exited“ aus – nur beim Verlassen der Blase ausblenden
            val p = SwingUtilities.convertPoint(e.component, e.point, this@UserMessageView)
            if (!contains(p)) showActions(false)
        }
    }

    /** Wird gerade im Eingabefeld bearbeitet (hervorgehobener Rahmen). */
    var editing: Boolean = false
        set(value) {
            field = value
            line = if (value) ChatTheme.focusBorder else null
            repaint()
        }

    init {
        border = JBUI.Borders.empty(ChatTheme.PAD_V + 2, ChatTheme.PAD_H + 2)
        val header = JPanel(BorderLayout(JBUI.scale(6), 0)).apply { isOpaque = false }
        header.add(JBLabel(if (mode != null) "Du · ${mode.label}" else "Du").apply {
            font = ChatTheme.smallFont()
            foreground = ChatTheme.muted
        }, BorderLayout.CENTER)
        if (onEdit != null) actions.add(FlatButton(icon = AllIcons.Actions.Edit, tooltip = "Nachricht bearbeiten", surface = 2, compact = true, action = onEdit))
        if (onFork != null) actions.add(FlatButton(icon = AllIcons.Vcs.Branch, tooltip = "Fork: Chat bis hierher kopieren und dort weitermachen", surface = 2, compact = true, action = onFork))
        if (actions.componentCount > 0) {
            actions.reserved = actions.preferredSize
            actions.components.forEach { it.isVisible = false }
            header.add(actions, BorderLayout.EAST)
        }
        add(header)
        if (text.isNotBlank()) add(WrappingHtmlPane().apply { setHtml(MarkdownHtml.plain(text)) })
        if (attachments.isNotEmpty()) {
            add(JPanel(WrapLayout(JBUI.scale(4), JBUI.scale(4))).apply {
                isOpaque = false
                for (ref in attachments) {
                    add(attachmentChip(project, ref, surfaceLevel = 2,
                        onClick = if (ref.chat != null || ref.special != null) null else ({ FileLinks.open(project, ref.path + (ref.startLine?.let { ":$it" } ?: "")) })))
                }
            })
        }
        if (actions.componentCount > 0) installHover(this)
    }

    private fun installHover(c: Component) {
        c.addMouseListener(hover)
        if (c is Container) c.components.forEach { installHover(it) }
    }

    private fun showActions(show: Boolean) {
        if (actions.components.all { it.isVisible == show }) return
        actions.components.forEach { it.isVisible = show }
        actions.revalidate()
        actions.repaint()
    }
}

/**
 * Hinweis- oder Fehlerzeile (z. B. Abbruch, Zusammenfassung). Mit [onContinue] erscheint darunter „Weiter“
 * (z. B. nach Schrittlimit oder abgeschnittener Antwort); sichtbar nur, solange [setContinueAvailable] es erlaubt.
 */
class NoticeView(
    text: String,
    isError: Boolean,
    /** Index der Nachricht im Chat (-1 = unbekannt). */
    val index: Int = -1,
    onContinue: (() -> Unit)? = null,
) : JPanel(BorderLayout(JBUI.scale(6), 0)) {

    private val continueRow: JPanel? = onContinue?.let { action ->
        JPanel(HorizontalLayout(JBUI.scale(6))).apply {
            isOpaque = false
            isVisible = false
            add(FlatButton("Weiter", AllIcons.Actions.Execute, "Lauf mit „Weiter“ fortsetzen", surface = 0, filled = true) { action() })
        }
    }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(0, 2)
        add(JBLabel(if (isError) AllIcons.General.Warning else AllIcons.General.Information).apply {
            verticalAlignment = JBLabel.TOP
            border = JBUI.Borders.emptyTop(JBUI.scale(1))
        }, BorderLayout.WEST)
        val textPane = WrappingHtmlPane().apply {
            setHtml(MarkdownHtml.plain(text).replace("<body>", "<body style=\"color: ${com.intellij.ui.ColorUtil.toHtmlColor(if (isError) ChatTheme.error else ChatTheme.muted)}\">"))
        }
        if (continueRow == null) {
            add(textPane, BorderLayout.CENTER)
        } else {
            add(JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))).apply {
                isOpaque = false
                add(textPane)
                add(continueRow)
            }, BorderLayout.CENTER)
        }
    }

    /** Blendet „Weiter“ ein bzw. aus (nur wenn die Notice einen Weiter-Hinweis trägt). */
    fun setContinueAvailable(available: Boolean) {
        val row = continueRow ?: return
        if (row.isVisible == available) return
        row.isVisible = available
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
    }
}

/**
 * Grenze einer Kontext-Komprimierung: alles darüber geht nur noch als Zusammenfassung an das Modell.
 * Klick klappt die Zusammenfassung auf.
 */
class CompactionView(project: Project, text: String, compaction: Compaction) : JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))) {
    private val chevron = JBLabel(AllIcons.General.ChevronRight)
    private val details = RoundedPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER)), ChatTheme.RADIUS, ChatTheme.cardBackground).apply {
        isVisible = false
        border = JBUI.Borders.empty(ChatTheme.PAD_V, ChatTheme.PAD_H)
    }

    init {
        isOpaque = false
        val header = RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS, fill = null).apply {
            border = JBUI.Borders.empty(ChatTheme.PAD_V - 4, 2)
            add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(chevron)
                add(JBLabel(AllIcons.Actions.Collapseall))
            }, BorderLayout.WEST)
            add(plainLabel(text).apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }, BorderLayout.CENTER)
            add(plainLabel(compaction.model.orEmpty()).apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }, BorderLayout.EAST)
        }
        header.toolTipText = "Ältere Nachrichten werden ab hier nur noch als Zusammenfassung an das Modell gesendet."
        header.onClick(onHover = { header.fill = if (it) ChatTheme.surface(1) else null; header.repaint() }) { toggle() }
        add(header)

        details.add(JBLabel("Zusammenfassung #${compaction.number}").apply { font = ChatTheme.boldFont() })
        details.add(WrappingHtmlPane { FileLinks.open(project, it) }.apply { setHtml(MarkdownHtml.toHtml(compaction.summary)) })
        if (compaction.changedFiles.isNotEmpty()) {
            details.add(WrappingHtmlPane { FileLinks.open(project, it) }.apply {
                setHtml(MarkdownHtml.toHtml("**Geänderte Dateien:** " + compaction.changedFiles.joinToString(", ") { "`$it`" }))
            })
        }
        add(details)
    }

    private fun toggle() {
        details.isVisible = !details.isVisible
        chevron.icon = if (details.isVisible) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
    }
}

/**
 * Aufeinanderfolgende Tool-Aufrufe als eine einklappbare Karte.
 * Eingeklappt (Standard) ist nur eine Zeile mit der Anzahl sichtbar; die Zeilen der Aufrufe entstehen erst beim
 * ersten Aufklappen (lange Analysen haben Hunderte Aufrufe, die meist niemand ansieht).
 */
class ToolGroupView : RoundedPanel(StackLayout(0), ChatTheme.RADIUS, ChatTheme.cardBackground) {
    private val chevron = JBLabel(AllIcons.General.ChevronRight)
    private val title = JBLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val status = JBLabel()
    private val list = JPanel(StackLayout(0)).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(0, ROW_INSET, ROW_INSET, ROW_INSET)
    }
    private val calls = LinkedHashMap<String, Entry>()
    /** Alle Zeilen in Reihenfolge: Aufrufe und dazwischen liegende Gedankengänge. */
    private val rows = mutableListOf<Row>()
    private var expanded = false
    private var stopped = false

    /** Eine Zeile; ihre Ansicht entsteht erst beim Aufklappen. */
    private sealed interface Row

    private class ThinkingRow(val create: () -> ThinkingView) : Row {
        var created = false
    }

    /** Ein Aufruf: Daten immer, Zeile ([view]) erst nach dem Aufklappen. */
    private class Entry(val call: ToolCall, val info: () -> Pair<String, Icon>) : Row {
        var result: ToolResult? = null
        var cancelled = false
        var view: ToolCallView? = null
    }

    init {
        val header = RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS, fill = null).apply {
            border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H - 2, ChatTheme.PAD_V - 2, ChatTheme.PAD_H)
            add(chevron, BorderLayout.WEST)
            add(title, BorderLayout.CENTER)
            add(status, BorderLayout.EAST)
        }
        header.onClick(onHover = { header.fill = if (it) ChatTheme.surface(2) else null; header.repaint() }) { toggleExpanded() }
        add(header)
        add(list)
        updateHeader()
    }

    fun owns(id: String) = calls.containsKey(id)

    /** [info]: Beschreibung und Icon des Aufrufs – erst für die Zeile beim Aufklappen berechnet. */
    fun add(call: ToolCall, info: () -> Pair<String, Icon>) {
        if (calls.containsKey(call.id)) return
        stopped = false
        val entry = Entry(call, info)
        calls[call.id] = entry
        rows += entry
        if (expanded) createView(entry)
        updateHeader()
        revalidateUp()
    }

    /** Gedankengang vor den nächsten Aufrufen (Antwort ohne Text) – als aufklappbare Zeile in der Karte. */
    fun addThinking(create: () -> ThinkingView) {
        val row = ThinkingRow(create)
        rows += row
        if (expanded) createView(row)
        revalidateUp()
    }

    fun setResult(id: String, result: ToolResult, onlyIfMissing: Boolean = false) {
        val entry = calls[id] ?: return
        if (onlyIfMissing && entry.result != null) return
        entry.result = result
        entry.view?.setResult(result)
        updateHeader()
    }

    /** Lauf beendet: offene Aufrufe nicht mehr als laufend anzeigen. */
    fun stopRunning() {
        stopped = true
        calls.values.filter { it.result == null }.forEach {
            it.cancelled = true
            it.view?.markCancelled()
        }
        updateHeader()
    }

    internal fun toggleExpanded() {
        expanded = !expanded
        if (expanded) rows.forEach { createView(it) }
        list.isVisible = expanded
        chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        revalidateUp()
    }

    private fun createView(row: Row) {
        when (row) {
            is Entry -> if (row.view == null) createView(row)
            is ThinkingRow -> if (!row.created) {
                row.created = true
                list.add(row.create())
            }
        }
    }

    private fun createView(entry: Entry) {
        val (description, icon) = entry.info()
        val view = ToolCallView(entry.call, description, icon) { revalidateUp() }
        entry.result?.let { view.setResult(it) }
        if (entry.cancelled) view.markCancelled()
        entry.view = view
        list.add(view)
    }

    private fun updateHeader() {
        val count = calls.size
        val errors = calls.values.count { it.result?.isError == true }
        val running = !stopped && calls.values.any { it.result == null }
        title.text = buildString {
            append(count).append(if (count == 1) " Tool-Aufruf" else " Tool-Aufrufe")
            if (errors > 0) append(" · ").append(errors).append(if (errors == 1) " Fehler" else " Fehler")
        }
        status.icon = if (running) AnimatedIcon.Default.INSTANCE else null
        status.isVisible = running
    }

    private fun revalidateUp() {
        revalidate()
        repaint()
        (parent as? JComponent)?.revalidate()
    }
}

/**
 * Räumt eine fertige Antwort ohne Text auf, damit aufeinanderfolgende Tool-Aufrufe in einer Karte bleiben: Ohne
 * lesbaren Gedankengang entfällt [view]; sonst wandert er in die Tool-Karte direkt davor. Gibt es dort keine oder
 * landen die Aufrufe nicht in einer Karte ([grouped] = false), bleibt [view] stehen.
 */
internal fun foldToolOnlyReply(project: Project, view: AssistantMessageView, message: ChatMessage, grouped: Boolean) {
    if (!message.content.isNullOrBlank()) return
    val container = view.parent ?: return
    val hasCalls = message.toolCalls.isNotEmpty()
    if (message.reasoning.isNullOrBlank() && (hasCalls || !message.hasThinking)) {
        container.remove(view)
        return
    }
    if (!hasCalls || !grouped) return
    val group = container.components.lastOrNull { it.isVisible && it !== view } as? ToolGroupView ?: return
    container.remove(view)
    group.addThinking { ThinkingView(project).apply { finish(message.reasoning, message.reasoningMs) } }
}

/** Einrückung der Tool-Zeilen = Textanfang der Gruppen-Überschrift (Innenabstand + Chevron + Lücke). */
private const val CALL_INDENT = ChatTheme.PAD_H - 2 + 16 + 6

/** Abstand der Tool-Zeilen zum Kartenrand (für die abgerundete Hover-Fläche). */
private const val ROW_INSET = 4

/**
 * Ein Tool-Aufruf innerhalb einer [ToolGroupView]: Icon, Name, Ziel, Status; Klick zeigt das Ergebnis.
 * Name und Ziel ohne HTML-Label (Swing würde für jedes ein HTML-Dokument parsen); das Ergebnisfeld entsteht erst beim
 * ersten Aufklappen.
 */
class ToolCallView(
    val call: ToolCall,
    description: String,
    icon: Icon,
    private val onToggle: () -> Unit,
) : JPanel(StackLayout(0)) {
    private val label = object : com.intellij.ui.SimpleColoredComponent() {
        // Höhe wie ein Label (Schrift bzw. Icon) – SimpleColoredComponent rechnet etwas Luft dazu
        override fun getPreferredSize(): Dimension = super.getPreferredSize().also {
            it.height = maxOf(getFontMetrics(font).height, icon?.iconHeight ?: 0)
        }
    }.apply {
        isOpaque = false
        font = ChatTheme.smallFont()
        ipad = JBUI.emptyInsets()
        iconTextGap = JBUI.scale(6)
        this.icon = icon
        // Fremdtext (Pfade, Suchbegriffe): SimpleColoredComponent interpretiert kein HTML
        append(call.name)
        append("  " + description.take(140).replace(WHITESPACE, " "), com.intellij.ui.SimpleTextAttributes(com.intellij.ui.SimpleTextAttributes.STYLE_PLAIN, ChatTheme.muted))
    }
    /** Zusammenfassung des Tool-Ergebnisses – nie als HTML interpretieren. */
    private val status = plainLabel("…").apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val detailsHolder = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, CALL_INDENT - ROW_INSET, 4, ChatTheme.PAD_H - ROW_INSET)
    }
    /** Ergebnisfeld, erst beim ersten Aufklappen erzeugt. */
    private var detailsCard: JComponent? = null
    /** Ergebnistext für die Details. */
    private var detailText: String? = null

    var hasResult = false
        private set
    var isError = false
        private set

    init {
        isOpaque = false
        val row = RoundedPanel(BorderLayout(JBUI.scale(8), 0), ChatTheme.RADIUS_SMALL, fill = null).apply {
            border = JBUI.Borders.empty(3, CALL_INDENT - ROW_INSET, 3, ChatTheme.PAD_H - ROW_INSET)
            add(label, BorderLayout.CENTER)
            add(status, BorderLayout.EAST)
        }
        row.onClick(onHover = { row.fill = if (it && hasResult) ChatTheme.surface(2) else null; row.repaint() }) {
            if (hasResult) {
                val card = detailsCard ?: createDetails().also {
                    it.isVisible = false
                    detailsCard = it
                    detailsHolder.add(it, BorderLayout.CENTER)
                }
                card.isVisible = !card.isVisible
                onToggle()
            }
        }
        add(row)
        add(detailsHolder)
    }

    private fun createDetails(): JComponent {
        val details = JBTextArea().apply {
            // Caret bleibt am Anfang: sonst scrollt der Chat beim Aufklappen zum Ende des Ergebnisses
            (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE
            isEditable = false
            lineWrap = true
            isOpaque = false
            font = ChatTheme.monoFont(ChatTheme.codeFontSize() - com.intellij.ui.scale.JBUIScale.scale(1f))
            foreground = ChatTheme.foreground
            border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H - 2)
            text = detailText.orEmpty()
        }
        return RoundedPanel(BorderLayout(), ChatTheme.RADIUS - 4, ChatTheme.codeBackground).apply {
            add(details, BorderLayout.CENTER)
        }
    }

    fun setResult(result: ToolResult) {
        hasResult = true
        isError = result.isError
        status.text = (result.summary ?: if (result.isError) "Fehler" else "ok").take(60)
        status.foreground = if (result.isError) ChatTheme.error else ChatTheme.muted
        detailText = result.text.take(8000).trimEnd()
        // Bereits erzeugtes Feld ersetzen (Sichtbarkeit bleibt)
        detailsCard?.let { old ->
            detailsCard = createDetails().also {
                it.isVisible = old.isVisible
                detailsHolder.remove(old)
                detailsHolder.add(it, BorderLayout.CENTER)
            }
        }
        toolTipText = "Klicken für Details"
    }

    fun markCancelled() {
        if (hasResult) return
        status.text = "abgebrochen"
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}

/**
 * Antwort des Assistenten: Gedankengang (einklappbar, „Thinking“), Markdown-Text und Code-Blöcke.
 * Unsichtbar, solange weder Text noch Gedankengang vorhanden ist.
 */
class AssistantMessageView(
    private val project: Project,
    private val onImplementPlan: (() -> Unit)? = null,
    /** Abschlussbericht des Analyse-Modus als Datei speichern. */
    private val onSaveReport: ((String) -> Unit)? = null,
    /** Verlauf eines Sub-Agenten: „Kopieren“ nur an der Abschlussantwort, nicht an Zwischentexten vor Tool-Aufrufen. */
    private val compact: Boolean = false,
) : JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER + 2))), MessageSource {

    private val segmentPanel = JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER + 2))).apply { isOpaque = false }
    /** Gedankengang; erst bei Bedarf erzeugt. */
    private var thinking: ThinkingView? = null
    private val footer = JPanel(HorizontalLayout(JBUI.scale(6), javax.swing.SwingConstants.CENTER)).apply { isOpaque = false; isVisible = false }
    private val segmentViews = mutableListOf<Pair<MarkdownSegments.Segment, JComponent>>()
    private var markdown: String = ""
    /** Dauer der Gesamtantwort (grau, rechts neben den Aktionen); gesetzt von [setDuration]. */
    private var durationLabel: JComponent? = null

    override val sourceText: String get() = markdown

    init {
        isOpaque = false
        isVisible = false
        add(segmentPanel)
        add(footer)
    }

    /** Hat einen sichtbaren Thinking-Abschnitt. */
    val hasThinking: Boolean get() = thinking?.isVisible == true

    private fun thinkingView(): ThinkingView = thinking ?: ThinkingView(project).also {
        thinking = it
        add(it, 0)
    }

    /** Stream: bisheriger Gedankengang (evtl. noch leer) und ob das Modell gerade nachdenkt. */
    fun setReasoning(reasoning: String, phase: ThinkingPhase) {
        if (phase == ThinkingPhase.NONE) removeThinking()
        else thinkingView().update(reasoning, thinking = phase == ThinkingPhase.RUNNING)
        isVisible = markdown.isNotBlank() || footer.isVisible || hasThinking
        revalidate()
    }

    private fun removeThinking() {
        thinking?.let { remove(it) }
        thinking = null
    }

    /** Lauf beendet bzw. Nachricht fertig: Shimmer stoppen. */
    fun stopThinking() {
        thinking?.stop()
    }

    fun setMarkdown(text: String) {
        if (text == markdown) return
        markdown = text
        // Sobald die Antwort beginnt, ist das Nachdenken vorbei
        if (text.isNotEmpty()) thinking?.stop()
        isVisible = text.isNotBlank() || footer.isVisible || hasThinking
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
                        view.pathHint = pathHint(segments, i)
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
                is MarkdownSegments.Code -> CodeBlockView(project, seg.language, seg.code, pathHint(segments, i))
            }
            segmentPanel.add(component)
            segmentViews += seg to component
            i++
        }
        replaceFrom(segments.size)
        segmentPanel.revalidate()
        segmentPanel.repaint()
    }

    /** Zieldatei eines Codeblocks: aus der Info-Zeile, sonst aus dem Text direkt davor. */
    private fun pathHint(segments: List<MarkdownSegments.Segment>, index: Int): String? {
        val code = segments[index] as? MarkdownSegments.Code ?: return null
        return code.pathHint ?: (segments.getOrNull(index - 1) as? MarkdownSegments.Text)?.let { CodeBlockHints.fromText(it.markdown) }
    }

    private fun replaceFrom(index: Int) {
        while (segmentViews.size > index) {
            val (_, c) = segmentViews.removeAt(segmentViews.lastIndex)
            segmentPanel.remove(c)
        }
    }

    fun finish(message: ChatMessage) {
        setMarkdown(message.content.orEmpty())
        if (message.hasThinking) thinkingView().finish(message.reasoning, message.reasoningMs)
        else removeThinking()
        footer.removeAll()
        if (message.mode == ChatMode.PLAN && message.toolCalls.isEmpty() && !message.content.isNullOrBlank() && onImplementPlan != null) {
            footer.add(FlatButton("Plan umsetzen", AllIcons.Actions.Execute, "Plan im Code-Modus umsetzen", surface = 0, filled = true) {
                onImplementPlan.invoke()
            })
        }
        if (message.mode == ChatMode.ANALYZE && message.toolCalls.isEmpty() && !message.content.isNullOrBlank() && onSaveReport != null) {
            footer.add(FlatButton("Bericht speichern…", AllIcons.Actions.MenuSaveall, "Bericht als Markdown-Datei speichern und öffnen", surface = 0, filled = true) {
                onSaveReport.invoke(message.content)
            })
        }
        if (!message.content.isNullOrBlank() && !(compact && message.toolCalls.isNotEmpty())) {
            footer.add(iconButton(AllIcons.Actions.Copy, "Antwort kopieren") {
                CopyPasteManager.getInstance().setContents(StringSelection(message.content))
            })
        }
        durationLabel?.let { footer.add(it) }
        footer.isVisible = footer.componentCount > 0
        isVisible = markdown.isNotBlank() || hasThinking
        revalidate()
    }

    /** Zeigt die Dauer der Gesamtantwort in der Fußzeile (diese Nachricht ist das Ende der Antwort). */
    fun setDuration(text: String, tooltip: String) {
        durationLabel?.let { footer.remove(it) }
        val label = mutedDurationLabel(text, tooltip)
        durationLabel = label
        footer.add(label)
        footer.isVisible = true
        footer.revalidate()
        footer.repaint()
    }
}

/** Graue Zeitangabe am Ende einer Antwort, die nicht mit einer Textantwort endet (z. B. Abbruch, Fehler). */
class DurationView(text: String, tooltip: String) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(0, 2)
        add(mutedDurationLabel(text, tooltip), BorderLayout.WEST)
    }
}

private fun mutedDurationLabel(text: String, tooltip: String): JComponent =
    plainLabel(text).apply {
        font = ChatTheme.smallFont()
        foreground = ChatTheme.muted
        toolTipText = tooltip
    }
