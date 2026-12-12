package oo.assistant.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.Action
import javax.swing.JComponent

/**
 * Review-Ansicht des Tabs „Änderungen“ als großes modales Fenster – gleiche Funktionen
 * (Datei/Abschnitt/alles übernehmen oder verwerfen), nur mit mehr Platz für den Diff.
 */
class ReviewDialog(private val project: Project, private val initialPath: String?) : DialogWrapper(project, true) {

    private lateinit var panel: ReviewPanel

    /** Zuletzt ausgewählte Datei, damit der Tab nach dem Schließen dort weitermacht. */
    val selectedPath: String? get() = if (::panel.isInitialized) panel.selectedPath() else null

    init {
        title = "OO-Assistant – Änderungen"
        setOKButtonText("Schließen")
        init()
    }

    override fun createCenterPanel(): JComponent {
        panel = ReviewPanel(project, disposable, inDialog = true, initialPath = initialPath) { close(OK_EXIT_CODE) }
        panel.preferredSize = initialSize()
        return panel
    }

    override fun createActions(): Array<Action> = arrayOf(okAction)

    override fun getDimensionServiceKey() = "OOAssistant.ReviewDialog"

    override fun getPreferredFocusedComponent(): JComponent = panel

    /** Großzügig: ~85 % des IDE-Fensters, mindestens 900×600. */
    private fun initialSize(): Dimension {
        val frame = WindowManager.getInstance().getFrame(project)?.size
        val min = JBUI.size(900, 600)
        if (frame == null) return JBUI.size(1200, 800)
        return Dimension(maxOf(min.width, (frame.width * 0.85).toInt()), maxOf(min.height, (frame.height * 0.85).toInt()))
    }
}
