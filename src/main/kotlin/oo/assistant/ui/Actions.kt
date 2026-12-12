package oo.assistant.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatService
import oo.assistant.chat.CodeTarget
import oo.assistant.chat.PromptCommand
import oo.assistant.chat.PromptLibrary
import oo.assistant.sandbox.ProjectSandbox

/** Kontextmenü: Dateien/Ordner oder Auswahl als Anhang in den Chat übernehmen. */
class AddToChatAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        e.presentation.isEnabledAndVisible = project != null && (editor != null || !files.isNullOrEmpty())
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val service = ChatService.get(project)
        val sandbox = ProjectSandbox.get(project)
        val editor = e.getData(CommonDataKeys.EDITOR)
        val editorFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        if (editor != null && editorFile != null && editor.selectionModel.hasSelection()) {
            if (sandbox.isReadAllowed(editorFile)) selectionRef(editor, sandbox.relativePath(editorFile))?.let { service.addAttachment(it) }
        } else {
            val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) ?: editorFile?.let { arrayOf(it) } ?: return
            files.filter { sandbox.isReadAllowed(it) }.forEach {
                service.addAttachment(AttachmentRef(sandbox.relativePath(it), isDirectory = it.isDirectory))
            }
        }
        ChatToolWindowFactory.showChat(project)
    }
}

/**
 * Editor-Aktion, die einen Befehl der Prompt-Bibliothek auf die Markierung bzw. – ohne Markierung – auf das
 * Symbol an der Cursorposition anwendet (wie die „AI Actions“ des JetBrains AI Assistant).
 */
abstract class CodeCommandAction(private val command: () -> PromptCommand) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = project != null && editor != null && file != null && file.isInLocalFileSystem
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        runOnCode(project, editor, file, command(), "")
    }

    companion object {
        /** Gemeinsamer Ablauf für Editor-Aktionen und die Intention „Mit OO Assistant beheben“. */
        fun runOnCode(project: Project, editor: Editor, file: VirtualFile, command: PromptCommand, arguments: String) {
            val sandbox = ProjectSandbox.get(project)
            if (!sandbox.isReadAllowed(file)) {
                notify(project, "${file.name} ist für OO Assistant gesperrt (Deny-Liste bzw. .aiignore).")
                return
            }
            val service = ChatService.get(project)
            if (service.isRunning) {
                notify(project, "OO Assistant arbeitet noch – bitte warten oder den laufenden Auftrag abbrechen.")
                return
            }
            val rel = sandbox.relativePath(file)
            val target = CodeTarget(rel, editor.caretModel.logicalPosition.line + 1, selectionRef(editor, rel))
            ChatToolWindowFactory.showChat(project)
            service.runCommandOnCode(command, arguments, target)
        }

        fun notify(project: Project, text: String) {
            NotificationGroupManager.getInstance().getNotificationGroup("OO Assistant")
                .createNotification(text, NotificationType.INFORMATION)
                .notify(project)
        }
    }
}

/** Editor: markierten Code bzw. das Symbol am Cursor im Ask-Modus erklären lassen. */
class ExplainSelectionAction : CodeCommandAction({ PromptLibrary.EXPLAIN })

/** Editor: Dokumentationskommentare erzeugen (Code-Modus, Änderungen im Review). */
class GenerateDocsAction : CodeCommandAction({ PromptLibrary.DOCS })

/** Editor: Unit-Tests erzeugen (Code-Modus, Änderungen im Review). */
class GenerateTestsAction : CodeCommandAction({ PromptLibrary.TESTS })

/** Editor: Refactorings vorschlagen (Ask-Modus, nur Vorschläge). */
class SuggestRefactoringAction : CodeCommandAction({ PromptLibrary.REFACTOR })

/** Editor: Code auf Fehler und Risiken prüfen (Ask-Modus). */
class FindProblemsAction : CodeCommandAction({ PromptLibrary.REVIEW })

class OpenRulesFileAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { RulesFile.openOrCreate(it) }
    }
}
