package oo.assistant.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.TextDiffType
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.agent.Prompts
import oo.assistant.agent.RuleInjection
import oo.assistant.agent.RulesLoader
import oo.assistant.changes.ChangeTracker
import oo.assistant.chat.ChatService
import oo.assistant.chat.InlineEditPrompt
import oo.assistant.chat.InlineEditPrompt.Mode
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.ModelCatalog
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JPanel

/**
 * Editor (Strg+\): Anweisung in einem kleinen Popup am Cursor eingeben; das Modell schreibt die markierten Zeilen um
 * bzw. fügt an der Cursorposition Code ein. Das Ergebnis steht sofort im Editor (farbig markiert) und im Review;
 * eine Leiste über dem Editor bietet Annehmen, Verwerfen, Diff und Nachbessern.
 */
class InlineEditAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && file != null && file.isInLocalFileSystem && !editor.isViewer
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        InlineEditService.get(project).invoke(editor, file)
    }
}

@Service(Service.Level.PROJECT)
class InlineEditService(private val project: Project, internal val scope: CoroutineScope) {
    /** Offene Inline-Bearbeitung pro Dokument (nur im EDT verwendet). */
    private val sessions = HashMap<Document, InlineEditSession>()

    fun invoke(editor: Editor, file: VirtualFile) {
        val document = editor.document
        sessions[document]?.let { existing ->
            when {
                existing.isGenerating -> CodeCommandAction.notify(project, "Die Inline-Bearbeitung läuft noch.")
                existing.contains(editor.caretModel.offset) ->
                    askInstruction(editor, "Vorschlag nachbessern") { existing.generate(it) }
                else -> {
                    CodeCommandAction.notify(project, "In dieser Datei wartet noch eine Inline-Änderung – bitte erst annehmen oder verwerfen.")
                    existing.reveal()
                }
            }
            return
        }
        val sandbox = ProjectSandbox.get(project)
        if (!sandbox.isReadAllowed(file)) {
            CodeCommandAction.notify(project, "${file.name} ist für OO Assistant gesperrt (Deny-Liste bzw. .aiignore).")
            return
        }
        val rel = sandbox.relativePath(file)
        try {
            sandbox.resolveForWrite(rel)
        } catch (e: Exception) {
            CodeCommandAction.notify(project, "${file.name} darf OO Assistant nicht ändern: ${e.message}")
            return
        }
        val region = region(editor)
        val title = when (region.mode) {
            Mode.REPLACE -> "Markierte Zeilen ändern"
            else -> "Code einfügen"
        }
        askInstruction(editor, title) { instruction ->
            val session = InlineEditSession(project, this, editor, file, rel, region)
            sessions[document] = session
            EditorUtil.disposeWithEditor(editor, session)
            session.generate(instruction)
        }
    }

    internal fun removed(session: InlineEditSession) {
        if (sessions[session.document] === session) sessions.remove(session.document)
    }

    /** Ganze markierte Zeilen; ohne Markierung die leere Cursorzeile bzw. eine neue Zeile hinter der Cursorzeile. */
    private fun region(editor: Editor): InlineEditSession.Region {
        val doc = editor.document
        val sel = editor.selectionModel
        if (sel.hasSelection() && sel.selectionEnd > sel.selectionStart) {
            val from = doc.getLineNumber(sel.selectionStart)
            var to = doc.getLineNumber(sel.selectionEnd)
            if (to > from && doc.getLineStartOffset(to) == sel.selectionEnd) to--
            return InlineEditSession.Region(doc.getLineStartOffset(from), doc.getLineEndOffset(to), Mode.REPLACE)
        }
        val line = doc.getLineNumber(editor.caretModel.offset)
        val start = doc.getLineStartOffset(line)
        val end = doc.getLineEndOffset(line)
        return if (doc.getText(TextRange(start, end)).isBlank()) InlineEditSession.Region(start, end, Mode.FILL)
        else InlineEditSession.Region(end, end, Mode.INSERT_AFTER)
    }

    private fun askInstruction(editor: Editor, title: String, onSubmit: (String) -> Unit) {
        val field = JBTextField().apply {
            emptyText.text = "z. B. „Fehlerbehandlung ergänzen“ – Enter senden, Esc abbrechen"
            preferredSize = Dimension(JBUI.scale(460), preferredSize.height)
        }
        val panel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(6)
            add(field, BorderLayout.CENTER)
        }
        val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, field)
            .setTitle("OO Assistant: $title")
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setCancelOnClickOutside(true)
            .setCancelKeyEnabled(true)
            .createPopup()
        field.addActionListener {
            val text = field.text.trim()
            if (text.isNotEmpty()) {
                popup.closeOk(null)
                onSubmit(text)
            }
        }
        popup.showInBestPositionFor(editor)
    }

    companion object {
        fun get(project: Project): InlineEditService = project.service()
    }
}

/**
 * Eine Inline-Bearbeitung: Bereich, Ursprungstext, aktueller Vorschlag (als [RangeMarker]), Markierung im Editor und
 * Leiste über dem Editor. Der Vorschlag steht direkt im Dokument und im Review; Verwerfen stellt den Ursprungstext her.
 */
class InlineEditSession(
    private val project: Project,
    private val service: InlineEditService,
    private val editor: Editor,
    private val file: VirtualFile,
    private val rel: String,
    region: Region,
) : Disposable {
    data class Region(val start: Int, val end: Int, val mode: Mode)

    val document: Document = editor.document
    private val mode = region.mode
    /** Zeilenumbruch vor eingefügtem Code ([Mode.INSERT_AFTER]). */
    private val prefix = if (mode == Mode.INSERT_AFTER) "\n" else ""
    /** Text des Bereichs vor der ersten Änderung – Grundlage für „Verwerfen“ und „Diff“. */
    private val originalText = document.getText(TextRange(region.start, region.end))
    /** Ganzer Bereich (bei [Mode.INSERT_AFTER] inklusive [prefix]). */
    private var marker: RangeMarker = document.createRangeMarker(region.start, region.end)
    private val instructions = mutableListOf<String>()
    private var applied = false
    private var highlighter: RangeHighlighter? = null
    private var banner: EditorNotificationPanel? = null
    private var job: Job? = null
    private var disposed = false

    val isGenerating: Boolean get() = job?.isActive == true

    fun contains(offset: Int): Boolean = marker.isValid && offset in marker.startOffset..marker.endOffset

    fun reveal() {
        if (!marker.isValid) return
        editor.caretModel.moveToOffset(marker.startOffset)
        editor.scrollingModel.scrollToCaret(com.intellij.openapi.editor.ScrollType.CENTER)
    }

    /** Erste Erzeugung bzw. Nachbessern des aktuellen Vorschlags. */
    fun generate(instruction: String) {
        if (disposed || isGenerating || !marker.isValid) return
        val settings = AssistantSettings.get()
        val model = ChatService.get(project).current.model.ifBlank { settings.chatModel.orEmpty() }
        if (model.isBlank()) {
            CodeCommandAction.notify(project, "Kein Modell gewählt – bitte im Chat oder in den Einstellungen festlegen.")
            if (!applied) Disposer.dispose(this)
            return
        }
        val text = document.text
        val start = contentStart()
        val end = marker.endOffset
        val current = text.substring(start, end)
        val lines = touchedLines()
        // Nach dem ersten Vorschlag wird dieser umgeschrieben (Ersetzen statt Einfügen)
        val promptMode = if (applied) Mode.REPLACE else mode
        val (before, after) = when (promptMode) {
            Mode.INSERT_AFTER -> text.substring(0, end) to text.substring(end)
            else -> text.substring(0, start) to text.substring(end)
        }
        val history = instructions.toList()
        instructions += instruction
        highlight(generating = true)
        showBanner(generating = true, model = model)
        job = service.scope.launch {
            try {
                val prompt = InlineEditPrompt.build(rel, language(), before, if (promptMode == Mode.REPLACE) current else "", after, promptMode, instruction, history)
                val code = request(model, prompt)
                withContext(Dispatchers.EDT) { apply(code, expectedLines = lines) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.EDT) { afterFailure(null) }
                throw e
            } catch (e: Exception) {
                LOG.info("Inline-Bearbeitung fehlgeschlagen", e)
                withContext(Dispatchers.EDT) { afterFailure(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private suspend fun request(model: String, prompt: String): String? {
        val rules = RulesLoader.load(project)
        val scoped = RuleInjection.renderAll(RuleInjection.matching(rules.scoped, setOf(rel), emptySet()))
        val system = Prompts.inlineEdit(listOf(rules.text, scoped).filter { it.isNotBlank() }.joinToString("\n\n"))
        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(listOf(
                buildJsonObject { put("role", "system"); put("content", system) },
                buildJsonObject { put("role", "user"); put("content", prompt) },
            )))
            put("max_tokens", minOf(MAX_TOKENS, ModelCatalog.get().maxOutputTokens(model)))
        }
        val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
        var lastUpdate = 0L
        var received = 0
        val result = client.streamChat(body) { delta ->
            received += delta.length
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 300) {
                lastUpdate = now
                val chars = received
                ApplicationManager.getApplication().invokeLater({ banner?.text = "OO Assistant schreibt … ($chars Zeichen)" }, project.disposed)
            }
        }
        if (result.finishReason == "length") throw IllegalStateException("Antwort abgeschnitten (Ausgabelimit) – bitte einen kleineren Bereich markieren.")
        return InlineEditPrompt.extractCode(result.content)
    }

    /** Anfang des bearbeiteten Textes (hinter [prefix]). */
    private fun contentStart(): Int = marker.startOffset + prefix.length.coerceAtMost(marker.endOffset - marker.startOffset)

    /** Alle Zeilen, die der Bereich berührt – samt Eingaben direkt daneben, die der [marker] nicht erfasst. */
    private fun touchedLines(): String = document.getText(TextRange(
        document.getLineStartOffset(document.getLineNumber(contentStart())),
        document.getLineEndOffset(document.getLineNumber(marker.endOffset)),
    ))

    /** Übernimmt [code] an der aktuellen Stelle des Bereichs: Der Nutzer kann inzwischen darüber getippt haben. */
    private fun apply(code: String?, expectedLines: String) {
        if (disposed) return
        val inserting = !applied && mode == Mode.INSERT_AFTER
        // Beim Einfügen zählt nur die Stelle: immer hinter die ganze Zeile, auch wenn dort weitergetippt wurde
        if (!marker.isValid || (!inserting && touchedLines() != expectedLines)) {
            afterFailure("Der Bereich wurde während der Erzeugung geändert – nichts übernommen.")
            return
        }
        val end = if (inserting) document.getLineEndOffset(document.getLineNumber(marker.endOffset)) else marker.endOffset
        val start = if (inserting) end else contentStart()
        if (code == null || code == document.getText(TextRange(start, end)) || (mode != Mode.REPLACE && !applied && code.isBlank())) {
            afterFailure("Keine Änderung vorgeschlagen.")
            return
        }
        if (!FileDocumentManager.getInstance().requestWriting(document, project)) {
            afterFailure("Datei ist schreibgeschützt.")
            return
        }
        val tracker = ChangeTracker.get(project)
        if (!applied) tracker.beforeChange(rel, document.text, 0, null, historyLabel = "OO Assistant: vor Inline-Bearbeitung")
        val regionStart = if (inserting) start else marker.startOffset
        val replacement = if (inserting) prefix + code else code
        WriteCommandAction.writeCommandAction(project).withName("OO Assistant: Inline-Bearbeitung").run<RuntimeException> {
            document.replaceString(start, end, replacement)
        }
        marker.dispose()
        marker = document.createRangeMarker(regionStart, start + replacement.length)
        applied = true
        highlight(generating = false)
        showBanner(generating = false)
        service.scope.launch { tracker.finishRun() }
    }

    /** Fehler bzw. Abbruch: vor dem ersten Vorschlag Sitzung beenden, sonst zum letzten Vorschlag zurück. */
    private fun afterFailure(message: String?) {
        if (disposed) return
        if (message != null) CodeCommandAction.notify(project, "Inline-Bearbeitung: $message")
        if (instructions.isNotEmpty()) instructions.removeAt(instructions.lastIndex)
        if (!applied) {
            Disposer.dispose(this)
        } else {
            highlight(generating = false)
            showBanner(generating = false)
        }
    }

    private fun accept() {
        if (!marker.isValid) return Disposer.dispose(this)
        val from = document.getLineNumber(contentStart())
        val to = document.getLineNumber(marker.endOffset)
        Disposer.dispose(this)
        service.scope.launch { ChangeTracker.get(project).acceptLines(rel, from, to) }
    }

    private fun reject() {
        if (marker.isValid && FileDocumentManager.getInstance().requestWriting(document, project)) {
            val start = marker.startOffset
            val end = marker.endOffset
            WriteCommandAction.writeCommandAction(project).withName("OO Assistant: Inline-Bearbeitung verwerfen").run<RuntimeException> {
                document.replaceString(start, end, originalText)
            }
        }
        Disposer.dispose(this)
        ChangeTracker.get(project).refreshAsync()
    }

    private fun showDiff() {
        if (!marker.isValid) return
        val proposal = document.getText(TextRange(marker.startOffset, marker.endOffset)).removePrefix(prefix)
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "Inline-Bearbeitung: ${file.name}",
            factory.create(project, originalText, file.fileType),
            factory.create(project, proposal, file.fileType),
            "Vorher",
            "Vorschlag",
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    private fun highlight(generating: Boolean) {
        highlighter?.let { editor.markupModel.removeHighlighter(it) }
        highlighter = null
        if (!marker.isValid) return
        val start = contentStart()
        val color = when {
            generating -> PENDING
            originalText.isEmpty() -> TextDiffType.INSERTED.getColor(editor)
            else -> TextDiffType.MODIFIED.getColor(editor)
        }
        highlighter = editor.markupModel.addRangeHighlighter(
            start, marker.endOffset, HighlighterLayer.SELECTION - 1,
            TextAttributes().apply { backgroundColor = color },
            HighlighterTargetArea.LINES_IN_RANGE,
        )
    }

    private fun showBanner(generating: Boolean, model: String? = null) {
        val fileEditor = textEditor() ?: return
        removeBanner()
        val panel = EditorNotificationPanel(fileEditor, EditorNotificationPanel.Status.Info).icon(AssistantIcons.Assistant)
        if (generating) {
            panel.text = "OO Assistant arbeitet … " + (model?.let { "($it)" } ?: "")
            panel.createActionLabel("Abbrechen") { job?.cancel() }
        } else {
            val lines = if (marker.isValid) {
                val from = document.getLineNumber(contentStart()) + 1
                val to = document.getLineNumber(marker.endOffset) + 1
                if (from == to) "Zeile $from" else "Zeilen $from–$to"
            } else ""
            panel.text = "OO Assistant: Vorschlag eingefügt ($lines) – steht auch im Review"
            panel.createActionLabel("Annehmen") { accept() }
            panel.createActionLabel("Verwerfen") { reject() }
            panel.createActionLabel("Diff") { showDiff() }
            panel.createActionLabel("Nachbessern…") {
                reveal()
                InlineEditService.get(project).invoke(editor, file)
            }
        }
        FileEditorManager.getInstance(project).addTopComponent(fileEditor, panel)
        banner = panel
    }

    private fun removeBanner() {
        val panel = banner ?: return
        banner = null
        textEditor()?.let { FileEditorManager.getInstance(project).removeTopComponent(it, panel) }
    }

    private fun textEditor(): TextEditor? =
        FileEditorManager.getInstance(project).getAllEditors(file).filterIsInstance<TextEditor>().firstOrNull { it.editor === editor }

    private fun language(): String = file.fileType.name

    override fun dispose() {
        if (disposed) return
        disposed = true
        job?.cancel()
        highlighter?.let { runCatching { editor.markupModel.removeHighlighter(it) } }
        highlighter = null
        runCatching { removeBanner() }
        marker.dispose()
        service.removed(this)
    }

    private companion object {
        val LOG = logger<InlineEditSession>()
        const val MAX_TOKENS = 16_000
        val PENDING = JBColor(0xEAF1FB, 0x2D3548)
    }
}
