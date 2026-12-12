package oo.assistant.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory

class ChatToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val factory = ContentFactory.getInstance()
        val chatContent = factory.createContent(null, CHAT_TAB, false)
        chatContent.component = ChatPanel(project, chatContent)
        chatContent.isCloseable = false
        val reviewContent = factory.createContent(null, REVIEW_TAB, false)
        reviewContent.component = ReviewPanel(project, reviewContent)
        reviewContent.isCloseable = false
        toolWindow.contentManager.addContent(chatContent)
        toolWindow.contentManager.addContent(reviewContent)
        toolWindow.contentManager.setSelectedContent(chatContent)
    }

    companion object {
        const val ID = "OO Assistant"
        const val CHAT_TAB = "Chat"
        const val REVIEW_TAB = "Änderungen"

        fun showChat(project: Project) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow(ID) ?: return
            tw.show {
                tw.contentManager.findContent(CHAT_TAB)?.let { tw.contentManager.setSelectedContent(it) }
            }
        }
    }
}
