package oo.assistant.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.EditorContext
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
            if (sandbox.isReadAllowed(editorFile)) {
                val doc = editor.document
                service.addAttachment(AttachmentRef(
                    sandbox.relativePath(editorFile),
                    startLine = doc.getLineNumber(editor.selectionModel.selectionStart) + 1,
                    endLine = doc.getLineNumber(editor.selectionModel.selectionEnd) + 1,
                ))
            }
        } else {
            val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) ?: editorFile?.let { arrayOf(it) } ?: return
            files.filter { sandbox.isReadAllowed(it) }.forEach {
                service.addAttachment(AttachmentRef(sandbox.relativePath(it), isDirectory = it.isDirectory))
            }
        }
        ChatToolWindowFactory.showChat(project)
    }
}

/** Editor: markierten Code im Ask-Modus erklären lassen. */
class ExplainSelectionAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && editor.selectionModel.hasSelection()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val sandbox = ProjectSandbox.get(project)
        if (!sandbox.isReadAllowed(file)) return
        val service = ChatService.get(project)
        if (service.isRunning) return
        val doc = editor.document
        val context = EditorContext(
            sandbox.relativePath(file), editor.caretModel.logicalPosition.line + 1,
            doc.getLineNumber(editor.selectionModel.selectionStart) + 1, doc.getLineNumber(editor.selectionModel.selectionEnd) + 1,
        )
        service.setMode(ChatMode.ASK)
        ChatToolWindowFactory.showChat(project)
        service.send("Erkläre den markierten Code: Zweck, Ablauf und Besonderheiten.", emptyList(), context)
    }
}

class OpenRulesFileAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { RulesFile.openOrCreate(it) }
    }
}
