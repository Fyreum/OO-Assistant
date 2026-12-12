package oo.assistant.ui

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import oo.assistant.chat.PromptLibrary
import oo.assistant.sandbox.ProjectSandbox

/**
 * Alt+Enter auf einer markierten Problemstelle: „Mit OO Assistant beheben“. Übergibt die Meldungen der Zeile
 * (bzw. der Markierung) und den umgebenden Code an den Agenten im Code-Modus; die Änderung landet im Review.
 */
class FixWithAssistantIntention : IntentionAction, DumbAware {

    override fun getText(): String = "Mit OO Assistant beheben"

    override fun getFamilyName(): String = "OO Assistant"

    override fun startInWriteAction(): Boolean = false

    /** Keine Vorschau: die Aktion startet einen Agentenlauf, sie ändert nichts direkt. */
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        if (editor == null || file == null) return false
        val vf = file.virtualFile ?: return false
        if (!vf.isInLocalFileSystem || !ProjectSandbox.get(project).isReadAllowed(vf)) return false
        return problems(project, editor.document, lineRange(editor), limit = 1).isNotEmpty()
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) return
        val vf = file.virtualFile ?: return
        val list = problems(project, editor.document, lineRange(editor), limit = MAX_PROBLEMS)
        if (list.isEmpty()) return
        val rel = ProjectSandbox.get(project).relativePath(vf)
        val arguments = buildString {
            append("Gemeldete Probleme in ").append(rel).append(":\n")
            for (p in list) append("- Zeile ").append(p.line).append(" [").append(p.severity).append("] ").append(p.message).append('\n')
        }
        CodeCommandAction.runOnCode(project, editor, vf, PromptLibrary.FIX, arguments)
    }

    private data class Problem(val line: Int, val severity: String, val message: String)

    /** Zeilen der Markierung, sonst die Cursorzeile (0-basiert, inklusive). */
    private fun lineRange(editor: Editor): IntRange {
        val doc = editor.document
        val sel = editor.selectionModel
        if (sel.hasSelection()) return doc.getLineNumber(sel.selectionStart)..doc.getLineNumber(sel.selectionEnd)
        val line = editor.caretModel.logicalPosition.line
        return line..line
    }

    /** Vorhandene Highlights (Fehler, Warnungen, schwache Warnungen) im Zeilenbereich – ohne neue Analyse. */
    private fun problems(project: Project, doc: Document, lines: IntRange, limit: Int): List<Problem> {
        if (doc.lineCount == 0) return emptyList()
        val first = lines.first.coerceIn(0, doc.lineCount - 1)
        val last = lines.last.coerceIn(first, doc.lineCount - 1)
        val start = doc.getLineStartOffset(first)
        val end = doc.getLineEndOffset(last)
        val result = LinkedHashSet<Problem>()
        DaemonCodeAnalyzerEx.processHighlights(doc, project, HighlightSeverity.WEAK_WARNING, start, end) { info: HighlightInfo ->
            val message = info.description
            if (!message.isNullOrBlank() && info.endOffset >= start && info.startOffset <= end) {
                result += Problem(doc.getLineNumber(info.startOffset.coerceIn(0, doc.textLength)) + 1, info.severity.name, message.take(400))
            }
            result.size < limit
        }
        return result.sortedBy { it.line }
    }

    private companion object {
        const val MAX_PROBLEMS = 20
    }
}
