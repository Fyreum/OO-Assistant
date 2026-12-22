package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import oo.assistant.agent.AgentEvent
import oo.assistant.agent.SubagentStatus
import oo.assistant.agent.SubagentTask
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Role
import oo.assistant.chat.SubagentTranscript
import oo.assistant.llm.StreamAccumulator
import oo.assistant.llm.ThinkingPhase
import oo.assistant.llm.ToolCall
import oo.assistant.tools.AgentTool
import oo.assistant.tools.RunSubagentsTool
import oo.assistant.tools.ToolRegistry
import oo.assistant.tools.ToolResult
import java.awt.BorderLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/** Beschreibung und Icon von Tool-Aufrufen – gemeinsam für den Chat und die Verläufe der Sub-Agenten. */
class ToolPresenter(private val project: Project) {
    val tools: List<AgentTool> by lazy { ToolRegistry.tools(project) }

    fun args(call: ToolCall): JsonObject? = try {
        StreamAccumulator.json.parseToJsonElement(call.arguments) as? JsonObject
    } catch (_: Exception) {
        null
    }

    fun describe(call: ToolCall): String = try {
        args(call)?.let { a -> tools.firstOrNull { it.name == call.name }?.describeCall(a) } ?: ""
    } catch (_: Exception) {
        ""
    }

    /** Datei-Icon wie im Projektbaum, wenn sich der Aufruf auf eine Datei bezieht, sonst ein Icon je Tool-Art. */
    fun icon(call: ToolCall): Icon {
        val path = args(call)?.let { a -> listOf("path", "from", "source").firstNotNullOfOrNull { (a[it] as? JsonPrimitive)?.content } }
        if (!path.isNullOrBlank()) return FileIcons.forPath(project, path, isDirectory = call.name == "list_directory")
        val name = call.name
        return when {
            name == RunSubagentsTool.NAME -> AllIcons.Actions.Find
            name.startsWith("search") || name.startsWith("find") -> AllIcons.Actions.Search
            name.startsWith("go_to") -> AllIcons.Actions.Forward
            name.startsWith("vcs") -> AllIcons.Vcs.Branch
            name.startsWith("php") -> AllIcons.Nodes.Class
            name.startsWith("get_") || name.startsWith("list") || name.startsWith("read") -> AllIcons.Actions.Preview
            else -> AllIcons.Actions.Edit
        }
    }
}

/** Eingerückter Bereich mit Führungslinie links (wie ein verschachtelter Chat). */
private fun indented(content: JComponent, top: Int = 0): JComponent = JPanel(BorderLayout()).apply {
    isOpaque = false
    border = JBUI.Borders.compound(
        JBUI.Borders.empty(top, GUIDE_LEFT, 0, 0),
        JBUI.Borders.customLine(ChatTheme.cardBorder, 0, 2, 0, 0),
        JBUI.Borders.emptyLeft(GUIDE_GAP),
    )
    add(content, BorderLayout.CENTER)
}

/** Abstand der Führungslinie zum linken Rand (unter dem Chevron der Kopfzeile). */
private const val GUIDE_LEFT = ChatTheme.PAD_H - 2 + 7

/** Abstand zwischen Führungslinie und eingerücktem Inhalt. */
private const val GUIDE_GAP = 12

/**
 * Verlauf eines Sub-Agenten wie im Chat: Antworten als Markdown, aufeinanderfolgende Tool-Aufrufe als einklappbare
 * Karte, Hinweise als Zeile. Live (Stream, Tool-Ergebnisse) und aus dem gespeicherten Verlauf.
 *
 * Aufgebaut wird erst beim ersten Aufklappen ([ensureBuilt]): Bis dahin werden die Änderungen nur gesammelt. Lange
 * Analysen haben viele Sub-Agenten mit Dutzenden Nachrichten – deren Ansichten (HTML, Code-Editoren) würden sonst für
 * jeden Chat sofort erzeugt, auch wenn sie nie jemand aufklappt.
 */
class TranscriptView(private val project: Project, private val presenter: ToolPresenter) :
    JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER + 2))) {

    private var streaming: AssistantMessageView? = null
    private var pendingText: String? = null
    private var pendingReasoning: String = ""
    private var pendingThinking = ThinkingPhase.NONE
    private val owners = HashMap<String, ToolGroupView>()

    /** Ansichten erzeugt; vorher landen alle Änderungen in [deferred]. */
    private var built = false
    private val deferred = ArrayList<() -> Unit>()

    /** Stream-Text gebündelt anzeigen (wie im Haupt-Chat): mehrere Sub-Agenten streamen gleichzeitig. */
    private val flushTimer = javax.swing.Timer(FLUSH_MS) { flush() }.apply { isRepeats = false }

    /** Mindestens eine Nachricht angezeigt (dann wird ein gespeicherter Verlauf nicht erneut eingefügt). */
    var hasMessages = false
        private set

    init {
        isOpaque = false
    }

    /** Erzeugt die Ansichten für alle bisher gesammelten Änderungen (beim ersten Aufklappen). */
    fun ensureBuilt() {
        if (built) return
        built = true
        deferred.forEach { it() }
        deferred.clear()
        changed()
    }

    private fun whenBuilt(op: () -> Unit) {
        if (built) op() else deferred += op
    }

    fun streamStarted(thinkingExpected: Boolean = false) = whenBuilt {
        // Wiederholte Anfrage (z. B. nach Komprimierung): leere Ansicht des Fehlversuchs entfernen
        streaming?.let { if (!hasPending()) remove(it) }
        pendingText = null
        pendingReasoning = ""
        pendingThinking = ThinkingPhase.NONE
        streaming = AssistantMessageView(project, compact = true).also {
            add(it)
            if (thinkingExpected) it.setReasoning("", ThinkingPhase.RUNNING)
        }
        changed()
    }

    fun streamDelta(text: String, reasoning: String = "", thinking: ThinkingPhase = ThinkingPhase.NONE) {
        if (!built) {
            // Nur den neuesten Stand merken (jedes Delta enthält den ganzen bisherigen Text)
            val op = DeltaOp(text, reasoning, thinking)
            if (deferred.lastOrNull() is DeltaOp) deferred[deferred.lastIndex] = op else deferred += op
            return
        }
        pendingText = text
        pendingReasoning = reasoning
        pendingThinking = thinking
        // Eingeklappt: erst beim Aufklappen (bzw. mit der fertigen Nachricht) rendern
        if (isShowing && !flushTimer.isRunning) flushTimer.start()
    }

    private inner class DeltaOp(val text: String, val reasoning: String, val thinking: ThinkingPhase) : () -> Unit {
        override fun invoke() {
            pendingText = text
            pendingReasoning = reasoning
            pendingThinking = thinking
        }
    }

    private fun hasPending(): Boolean = !pendingText.isNullOrBlank() || pendingReasoning.isNotBlank()

    /** Zurückgehaltenen Stream-Text anzeigen (nach dem Aufklappen). */
    fun flush() {
        if (!built) return
        val text = pendingText ?: return
        val view = streaming ?: return
        val start = System.nanoTime()
        view.setMarkdown(text)
        view.setReasoning(pendingReasoning, pendingThinking)
        flushTimer.initialDelay = adaptiveDelay(start, FLUSH_MS)
        changed()
    }

    fun add(msg: ChatMessage, live: Boolean) {
        hasMessages = true
        whenBuilt { addNow(msg, live) }
    }

    /** Gespeicherter Verlauf (aus dem Chat-Verlauf); aufgebaut wird er erst beim Aufklappen. */
    fun setHistory(messages: List<ChatMessage>) {
        if (hasMessages) return
        messages.forEach { add(it, live = false) }
    }

    private fun addNow(msg: ChatMessage, live: Boolean) {
        when (msg.role) {
            Role.ASSISTANT -> {
                flushTimer.stop()
                val view = streaming ?: AssistantMessageView(project, compact = true).also { add(it) }
                streaming = null
                pendingText = null
                pendingReasoning = ""
                view.finish(msg)
                foldToolOnlyReply(project, view, msg, grouped = true)
                for (call in msg.toolCalls) {
                    // Aufeinanderfolgende Tool-Aufrufe (auch über mehrere Antworten ohne Text) landen in einer Karte
                    val group = (components.lastOrNull { it.isVisible } as? ToolGroupView) ?: ToolGroupView().also { add(it) }
                    group.add(call) { presenter.describe(call) to presenter.icon(call) }
                    owners[call.id] = group
                }
            }
            Role.TOOL -> msg.toolCallId?.let { id ->
                owners[id]?.setResult(id, ToolResult(msg.content.orEmpty(), msg.isError), onlyIfMissing = live)
            }
            Role.NOTICE -> {
                val compaction = msg.compaction
                add(if (compaction != null) CompactionView(project, msg.content.orEmpty(), compaction) else NoticeView(msg.content.orEmpty(), msg.isError))
            }
            Role.USER -> {}
        }
        changed()
    }

    fun setToolResult(id: String, result: ToolResult) = whenBuilt {
        owners[id]?.setResult(id, result)
    }

    fun stopRunning() = whenBuilt {
        flushTimer.stop()
        streaming?.let { if (!hasPending()) remove(it) else { flush(); it.stopThinking() } }
        streaming = null
        components.filterIsInstance<AssistantMessageView>().forEach { it.stopThinking() }
        components.filterIsInstance<ToolGroupView>().forEach { it.stopRunning() }
        changed()
    }

    private fun changed() {
        if (!built) return
        revalidate()
        repaint()
    }

    private companion object {
        const val FLUSH_MS = 120
    }
}

/**
 * Ein Sub-Agent: Kopfzeile mit Titel, Art, Stand und laufendem Tool; aufgeklappt eingerückt der Auftrag und sein
 * Verlauf ([TranscriptView]).
 */
class SubagentRunView(
    project: Project,
    presenter: ToolPresenter,
    title: String,
    kind: String,
    instructions: String?,
) : JPanel(StackLayout(JBUI.scale(2))) {

    private val chevron = JBLabel(AllIcons.General.ChevronRight)
    private val status = plainLabel("wartet").apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val spinner = JBLabel().apply { isVisible = false }
    /** Laufender Tool-Aufruf (nur eingeklappt sichtbar – aufgeklappt steht er im Verlauf). */
    private val action = plainLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted; isVisible = false }
    val transcript = TranscriptView(project, presenter)
    private val body = JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER + 2))).apply { isOpaque = false }
    private val bodyHolder = indented(body, top = 4).apply { isVisible = false }
    private var last: SubagentStatus? = null
    private val running: Boolean get() = last?.running == true
    private val titleLabel = JBLabel()
    /** Modell und Reasoning (sobald bekannt) in eigener Zeile – in der Kopfzeile würden sie bei schmalem Fenster abgeschnitten. */
    private val detailLabel = plainLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted; isVisible = false }
    private val titleText = title
    private val kindText = kind
    private var detailText: String? = null
    private val project = project
    /** Geänderte Dateien (Umsetzung), nach dem Ende des Sub-Agenten unter dem Verlauf. */
    private var changedView: JComponent? = null

    val expanded: Boolean get() = bodyHolder.isVisible

    init {
        isOpaque = false
        updateTitle()
        val header = RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS_SMALL, fill = null).apply {
            border = JBUI.Borders.empty(4, ChatTheme.PAD_H - 2 - 4, 4, ChatTheme.PAD_H - 4)
            add(chevron, BorderLayout.WEST)
            add(JPanel(StackLayout(0)).apply {
                isOpaque = false
                add(titleLabel)
                add(detailLabel)
                add(action)
            }, BorderLayout.CENTER)
            add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(status)
                add(spinner)
            }, BorderLayout.EAST)
        }
        header.onClick(onHover = { header.fill = if (it) ChatTheme.surface(1) else null; header.repaint() }) { toggle() }
        add(header)
        if (!instructions.isNullOrBlank()) body.add(BriefView(instructions))
        body.add(transcript)
        add(bodyHolder)
    }

    fun toggle() {
        if (!expanded) transcript.ensureBuilt()
        bodyHolder.isVisible = !bodyHolder.isVisible
        chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        updateAction()
        revalidate()
        repaint()
        if (expanded) transcript.flush()
    }

    /** Titel, Art und (sobald bekannt) Modell und Reasoning. */
    private fun updateTitle() {
        val esc = com.intellij.openapi.util.text.StringUtil::escapeXmlEntities
        titleLabel.text = "<html><nobr>${esc(titleText)}&nbsp;&nbsp;<span style=\"color:${ColorUtil.toHtmlColor(ChatTheme.muted)}\">${esc(kindText)}</span></nobr></html>"
        detailLabel.text = detailText.orEmpty()
        detailLabel.isVisible = !detailText.isNullOrBlank()
    }

    /** Geänderte Dateien eines umsetzenden Sub-Agenten (klickbare Pfade). */
    fun setChangedFiles(files: List<String>) {
        changedView?.let { body.remove(it) }
        changedView = if (files.isEmpty()) null else WrappingHtmlPane { FileLinks.open(project, it) }.apply {
            setHtml(MarkdownHtml.toHtml("**Geänderte Dateien:** " + files.joinToString(", ") { f ->
                val path = f.substringBefore(" (")
                "`$path`" + f.removePrefix(path)
            }))
        }.also { body.add(it) }
        revalidate()
        repaint()
    }

    fun setStatus(s: SubagentStatus) {
        if (s.detail != null && s.detail != detailText) {
            detailText = s.detail
            updateTitle()
        }
        last = s
        status.text = s.text
        spinner.icon = if (s.running) AnimatedIcon.Default.INSTANCE else null
        spinner.isVisible = s.running
        updateAction()
    }

    /** Lauf beendet: ein noch laufender oder wartender Sub-Agent gilt als abgebrochen. */
    fun stopRunning() {
        val s = last
        if (s == null || s.running || s.state == WAITING) {
            setStatus(s?.copy(state = CANCELLED, running = false, action = null) ?: SubagentStatus(CANCELLED, false, 0, 0))
        }
        transcript.stopRunning()
    }

    private fun updateAction() {
        val text = last?.action?.takeIf { running && !expanded }
        action.text = text.orEmpty()
        if (action.isVisible != (text != null)) {
            action.isVisible = text != null
            revalidate()
        }
    }

    private companion object {
        const val WAITING = "wartet"
        const val CANCELLED = "abgebrochen"
    }

    /** Auftrag an den Sub-Agenten: einklappbar, standardmäßig nur der Anfang. */
    private class BriefView(text: String) : JPanel(StackLayout(JBUI.scale(2))) {
        private val chevron = JBLabel(AllIcons.General.ChevronRight)
        /** Volltext erst beim ersten Aufklappen erzeugen. */
        private val full by lazy {
            indented(WrappingHtmlPane().apply {
                setHtml(MarkdownHtml.plain(text).replace("<body>", "<body style=\"color: ${ColorUtil.toHtmlColor(ChatTheme.muted)}\">"))
            }, top = 2).apply { isVisible = false }.also { add(it) }
        }

        init {
            isOpaque = false
            val preview = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(PREVIEW)
            val row = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(chevron, BorderLayout.WEST)
                add(plainLabel("Auftrag: $preview").apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }, BorderLayout.CENTER)
            }
            row.onClick {
                full.isVisible = !full.isVisible
                chevron.icon = if (full.isVisible) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
                revalidate()
                repaint()
            }
            add(row)
        }

        companion object {
            const val PREVIEW = 120
        }
    }
}

/**
 * Ein `run_subagents`-Aufruf: Kopfzeile als Karte (Anzahl, Gesamtstand), darunter eingerückt je Sub-Agent eine
 * [SubagentRunView] mit seinem Verlauf – live über [onSubagentEvent], aus dem Verlauf über [setResult].
 */
class SubagentsView(
    private val project: Project,
    private val presenter: ToolPresenter,
    call: ToolCall,
    /** Aus dem Verlauf geladen: eingeklappt anzeigen (Verläufe werden erst beim Aufklappen aufgebaut). */
    collapsed: Boolean = false,
) : JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))) {

    private val tasks: List<SubagentTask> = presenter.args(call)?.let { runCatching { SubagentTask.parseAll(it) }.getOrNull() }.orEmpty()
    private val chevron = JBLabel(if (collapsed) AllIcons.General.ChevronRight else AllIcons.General.ChevronDown)
    private val title = JBLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val status = plainLabel().apply { font = ChatTheme.smallFont(); foreground = ChatTheme.muted }
    private val spinner = JBLabel(AnimatedIcon.Default.INSTANCE)
    private val runsPanel = JPanel(StackLayout(JBUI.scale(ChatTheme.GAP_INNER))).apply { isOpaque = false }
    private val bodyHolder = indented(runsPanel, top = 2).apply { isVisible = !collapsed }
    private val runs = ArrayList<SubagentRunView>()
    private var hasResult = false
    private var stopped = false

    init {
        isOpaque = false
        val header = RoundedPanel(BorderLayout(JBUI.scale(6), 0), ChatTheme.RADIUS, ChatTheme.cardBackground).apply {
            border = JBUI.Borders.empty(ChatTheme.PAD_V - 2, ChatTheme.PAD_H - 2, ChatTheme.PAD_V - 2, ChatTheme.PAD_H)
            add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(chevron)
                add(JBLabel(AllIcons.Actions.Find))
            }, BorderLayout.WEST)
            add(title, BorderLayout.CENTER)
            add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(status)
                add(spinner)
            }, BorderLayout.EAST)
        }
        header.onClick(onHover = { header.fill = if (it) ChatTheme.surface(2) else ChatTheme.cardBackground; header.repaint() }) { toggle() }
        add(header)
        add(bodyHolder)
        tasks.forEachIndexed { i, _ -> run(i) }
        // Nur ein laufender Sub-Agent: gleich seinen Verlauf zeigen
        if (tasks.size == 1 && !collapsed) runs.single().toggle()
        updateHeader()
    }

    fun toggle() {
        bodyHolder.isVisible = !bodyHolder.isVisible
        chevron.icon = if (bodyHolder.isVisible) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        revalidate()
        repaint()
    }

    /** Alle Sub-Agenten aufklappen (Vorschau). */
    internal fun expandAll() = runs.filter { !it.expanded }.forEach { it.toggle() }

    fun setProgress(summary: String, agents: List<SubagentStatus>) {
        if (hasResult) return
        status.text = summary
        agents.forEachIndexed { i, s -> run(i).setStatus(s) }
        updateHeader()
    }

    fun onSubagentEvent(index: Int, event: AgentEvent) {
        val transcript = run(index).transcript
        when (event) {
            is AgentEvent.StreamStarted -> transcript.streamStarted(event.thinkingExpected)
            is AgentEvent.StreamDelta -> transcript.streamDelta(event.fullText, event.reasoning, event.thinking)
            is AgentEvent.MessageAdded -> transcript.add(event.message, live = true)
            is AgentEvent.ToolFinished -> transcript.setToolResult(event.call.id, event.result)
            else -> {}
        }
    }

    /**
     * Ergebnis des Aufrufs. [transcripts] (gespeicherte Verläufe) füllen nur Sub-Agenten, deren Verlauf noch leer ist –
     * live ist er schon da. Ohne Verläufe (Fehler, z. B. ungültige Aufgaben) erscheint der Ergebnistext.
     */
    fun setResult(result: ToolResult, transcripts: List<SubagentTranscript>, onlyIfMissing: Boolean = false) {
        if (onlyIfMissing && hasResult) return
        hasResult = true
        // Fehler mit Verläufen = Abbruch während der Sub-Agenten liefen
        val aborted = result.isError && transcripts.isNotEmpty()
        status.text = when {
            aborted -> "abgebrochen · " + transcripts.count { it.state == "fertig" } + "/" + transcripts.size + " fertig"
            else -> (result.summary ?: if (result.isError) "Fehler" else "fertig").take(80)
        }
        status.foreground = if (result.isError && !aborted) ChatTheme.error else ChatTheme.muted
        transcripts.forEachIndexed { i, t ->
            val run = run(i, t)
            run.setStatus(SubagentStatus.of(t))
            run.transcript.setHistory(t.messages)
            run.setChangedFiles(t.changedFiles)
            run.transcript.stopRunning()
        }
        // Ohne Verläufe (Fehler, Abbruch vor dem Start, Chats von vor dieser Anzeige): Ergebnistext statt leerer Sub-Agenten
        if (transcripts.isEmpty() && runs.none { it.transcript.hasMessages }) {
            runs.clear()
            runsPanel.removeAll()
            val text = result.text.replace(CALL_NUMBER, "")
            runsPanel.add(
                if (result.isError) NoticeView(text, isError = true)
                else WrappingHtmlPane { FileLinks.open(project, it) }.apply { setHtml(MarkdownHtml.toHtml(text)) },
            )
        }
        updateHeader()
        revalidate()
        repaint()
    }

    /** Lauf beendet: noch laufende Sub-Agenten als abgebrochen zeigen. */
    fun stopRunning() {
        stopped = true
        runs.forEach { it.stopRunning() }
        if (!hasResult && status.text.isBlank()) status.text = "abgebrochen"
        updateHeader()
    }

    private fun run(index: Int, transcript: SubagentTranscript? = null): SubagentRunView {
        while (runs.size <= index) {
            val i = runs.size
            val task = tasks.getOrNull(i)
            val fallback = if (i == index) transcript else null
            val view = SubagentRunView(
                project, presenter,
                title = task?.title ?: fallback?.title ?: "Sub-Agent ${i + 1}",
                kind = task?.kind?.label ?: fallback?.kind.orEmpty(),
                instructions = task?.let { t ->
                    t.instructions + (t.focus?.let { "\n\nEinstieg: $it" } ?: "") +
                        (if (t.writeScope.isNotEmpty()) "\n\nSchreibbereich: " + t.writeScope.joinToString(", ") else "")
                },
            )
            runs += view
            runsPanel.add(view)
        }
        return runs[index]
    }

    private fun updateHeader() {
        val count = maxOf(tasks.size, runs.size)
        title.text = if (count > 0) "Sub-Agenten · $count ${if (count == 1) "Aufgabe" else "Aufgaben"}" else "Sub-Agenten"
        val running = !stopped && !hasResult
        spinner.isVisible = running
        spinner.icon = if (running) AnimatedIcon.Default.INSTANCE else null
    }

    private companion object {
        val CALL_NUMBER = Regex("""^\[#\d+] """)
    }
}
