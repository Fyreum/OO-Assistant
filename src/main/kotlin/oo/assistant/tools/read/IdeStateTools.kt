package oo.assistant.tools.read

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.MainPassesRunner
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.psi.PsiDocumentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optBool
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.schema

/**
 * Führt die Code-Analyse (Highlighting + Inspections) der IDE für eine Datei aus.
 * Wichtigste Feedback-Schleife nach Änderungen im Code-Modus.
 */
class GetProblemsTool : AgentTool {
    override val name = "get_problems"
    override val access = ToolAccess.READ
    override val description = """
        Runs the IDE's code analysis (errors, warnings, inspections) on a file and returns problems with line numbers.
        Use after editing to verify your changes. For large files pass start_line/end_line to focus on the changed area.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        boolean("include_weak_warnings", "Also include weak warnings / typos (default false).")
        integer("start_line", "Only report problems from this line on.")
        integer("end_line", "Only report problems up to this line.")
    }
    override fun describeCall(args: JsonObject) = args.optString("path").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        readAction { ToolSupport.ensureTextFile(file) }
        DumbService.getInstance(ctx.project).waitForSmartMode()
        val minSeverity = if (args.optBool("include_weak_warnings") == true) HighlightSeverity.WEAK_WARNING else HighlightSeverity.WARNING
        withContext(Dispatchers.EDT) { PsiDocumentManager.getInstance(ctx.project).commitAllDocuments() }

        val infos: Map<Document, List<HighlightInfo>> = withContext(Dispatchers.IO) {
            // MainPassesRunner verlangt einen ProgressIndicatorEx (EmptyProgressIndicator genügt nicht).
            val indicator = ProgressIndicatorBase()
            val handle = coroutineContext.job.invokeOnCompletion { indicator.cancel() }
            try {
                ProgressManager.getInstance().runProcess<Map<Document, List<HighlightInfo>>>({
                    MainPassesRunner(ctx.project, "OO-Assistant: Analyse", null).runMainPasses(listOf(file), minSeverity)
                }, indicator)
            } finally {
                handle.dispose()
            }
        }
        val from = args.optInt("start_line") ?: 1
        val to = args.optInt("end_line") ?: Int.MAX_VALUE
        return readAction {
            val doc = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction ToolResult.error("Datei nicht lesbar.")
            val list = (infos[doc] ?: infos.values.flatten())
                .filter { it.severity >= minSeverity && !it.description.isNullOrBlank() }
                .map { Triple(ToolSupport.line(doc, it.startOffset), it.severity, it.description!!) }
                .filter { it.first in from..to }
                .distinct()
                .sortedWith(compareByDescending<Triple<Int, HighlightSeverity, String>> { it.second }.thenBy { it.first })
            val rel = ctx.sandbox.relativePath(file)
            if (list.isEmpty()) return@readAction ToolResult("Keine Probleme in $rel gefunden.", summary = "0 Probleme")
            val errors = list.count { it.second >= HighlightSeverity.ERROR }
            val sb = StringBuilder("$rel: ${list.size} Problem(e), davon $errors Fehler\n")
            for ((line, severity, description) in list.take(MAX)) {
                sb.append(line).append(": [").append(severity.name).append("] ").append(description.take(300))
                    .append("   | ").append(ToolSupport.lineText(doc, line).trim().take(120)).append('\n')
            }
            if (list.size > MAX) sb.append("… ${list.size - MAX} weitere\n")
            ToolResult(sb.toString(), summary = "${list.size} Probleme ($errors Fehler)")
        }
    }

    companion object {
        private const val MAX = 60
    }
}

class GetOpenEditorsTool : AgentTool {
    override val name = "get_open_editors"
    override val access = ToolAccess.READ
    override val description = "Returns the files currently open in the editor, the active file with caret line and the current selection."
    override val inputSchema = schema { }
    override fun describeCall(args: JsonObject) = ""

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.EDT) {
        val fem = FileEditorManager.getInstance(ctx.project)
        val open = fem.openFiles.filter { ctx.sandbox.isReadAllowed(it) }.map { ctx.sandbox.relativePath(it) }
        val editor = fem.selectedTextEditor
        val sb = StringBuilder("Geöffnete Dateien:\n")
        open.forEach { sb.append("  ").append(it).append('\n') }
        val active = editor?.virtualFile
        if (editor != null && active != null && ctx.sandbox.isReadAllowed(active)) {
            val caretLine = editor.caretModel.logicalPosition.line + 1
            sb.append("Aktive Datei: ${ctx.sandbox.relativePath(active)} (Cursor in Zeile $caretLine)\n")
            val selection = editor.selectionModel
            if (selection.hasSelection()) {
                val startLine = editor.document.getLineNumber(selection.selectionStart) + 1
                val endLine = editor.document.getLineNumber(selection.selectionEnd) + 1
                sb.append("Auswahl Zeilen $startLine–$endLine:\n")
                sb.append(ToolSupport.truncate(ToolSupport.numbered(editor.document, startLine, endLine), ctx.settings.maxToolResultChars / 2))
            }
        }
        ToolResult(sb.toString(), summary = "${open.size} Dateien")
    }
}
