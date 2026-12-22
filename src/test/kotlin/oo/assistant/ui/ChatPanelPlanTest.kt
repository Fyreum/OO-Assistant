package oo.assistant.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.HeavyPlatformTestCase
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.Role

/** „Plan umsetzen“ muss auch während der Bearbeitung einer Nachricht im Code-Modus laufen. */
class ChatPanelPlanTest : HeavyPlatformTestCase() {

    fun testImplementPlanDuringEditUsesCodeMode() {
        val service = ChatService.get(project)
        service.setMode(ChatMode.PLAN)
        service.current.messages += ChatMessage(Role.USER, content = "Plane X", mode = ChatMode.PLAN)
        service.current.messages += ChatMessage(Role.ASSISTANT, content = "Plan", mode = ChatMode.PLAN)
        val disposable = Disposer.newDisposable()
        try {
            val panel = ChatPanel(project, disposable)
            call(panel, "startEdit", 0, null)
            // Ohne Modell endet send() mit einem Hinweis – der Modus steht da schon fest
            call(panel, "implementPlan")
            assertEquals(ChatMode.CODE, service.current.mode)
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun call(panel: ChatPanel, method: String, vararg args: Any?) {
        ChatPanel::class.java.declaredMethods.single { it.name == method }.apply { isAccessible = true }.invoke(panel, *args)
    }
}
