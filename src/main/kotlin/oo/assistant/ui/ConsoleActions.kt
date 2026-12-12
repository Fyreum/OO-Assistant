package oo.assistant.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ExecutionDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatService
import oo.assistant.chat.ChatSnippet
import oo.assistant.chat.PromptLibrary
import oo.assistant.chat.SnippetOrigin

/**
 * Konsolen (Run, Debug, Tests): Ausgabe bzw. Markierung an den Chat übergeben. Gelesen wird nur der bereits
 * angezeigte Text – es wird nichts gestartet.
 */
abstract class ConsoleAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && consoleEditor(e) != null
    }

    /** Editor einer Konsole (kein Datei-Editor) mit Inhalt. */
    protected fun consoleEditor(e: AnActionEvent): Editor? {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        if (e.getData(ExecutionDataKeys.CONSOLE_VIEW) == null) return null
        if (FileDocumentManager.getInstance().getFile(editor.document)?.isInLocalFileSystem == true) return null
        return editor.takeIf { it.document.textLength > 0 }
    }

    /** Markierung bzw. das Ende der Ausgabe als Anhang (Konsole: das Ende enthält meist Exception und Exit-Code). */
    protected fun snippet(e: AnActionEvent, editor: Editor): AttachmentRef {
        val selected = editor.selectionModel.selectedText?.takeIf { it.isNotBlank() }
        val text = selected ?: editor.document.charsSequence.let { all ->
            val lines = all.lines()
            lines.takeLast(MAX_LINES).joinToString("\n").takeLast(MAX_CHARS)
        }
        val title = (e.getData(ExecutionDataKeys.RUN_CONTENT_DESCRIPTOR)?.displayName ?: "Konsole").take(80)
        return AttachmentRef("", chat = ChatSnippet(title, text, SnippetOrigin.CONSOLE))
    }

    private companion object {
        const val MAX_LINES = 400
        const val MAX_CHARS = 40_000
    }
}

/** Konsole: Ausgabe bzw. Markierung im Ask-Modus analysieren lassen (Ursache, betroffene Stellen, Lösung). */
class AnalyzeConsoleAction : ConsoleAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = consoleEditor(e) ?: return
        val service = ChatService.get(project)
        if (service.isRunning) {
            CodeCommandAction.notify(project, "OO Assistant arbeitet noch – bitte warten oder den laufenden Auftrag abbrechen.")
            return
        }
        ChatToolWindowFactory.showChat(project)
        if (!service.runCommand(PromptLibrary.ANALYZE, "", listOf(snippet(e, editor)), null)) {
            CodeCommandAction.notify(project, "Die Konsolenausgabe konnte nicht gesendet werden (Modell gewählt?).")
        }
    }
}

/** Konsole: Ausgabe bzw. Markierung als Anhang in die Chat-Eingabe übernehmen. */
class AddConsoleToChatAction : ConsoleAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = consoleEditor(e) ?: return
        ChatService.get(project).addAttachment(snippet(e, editor))
        ChatToolWindowFactory.showChat(project)
    }
}
