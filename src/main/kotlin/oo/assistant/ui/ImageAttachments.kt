package oo.assistant.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import oo.assistant.chat.ImageRef
import oo.assistant.chat.ImageStore
import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import javax.swing.ImageIcon
import kotlin.math.min

/** Bilder in der Zwischenablage bzw. in Drag-&-Drop-Daten. */
object ImageClipboard {
    fun hasImage(): Boolean = try {
        CopyPasteManager.getInstance().areDataFlavorsAvailable(DataFlavor.imageFlavor)
    } catch (_: Exception) {
        false
    }

    fun image(): Image? = try {
        CopyPasteManager.getInstance().getContents<Image>(DataFlavor.imageFlavor)
    } catch (_: Exception) {
        null
    }

    fun image(transferable: Transferable): Image? = try {
        if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) transferable.getTransferData(DataFlavor.imageFlavor) as? Image else null
    } catch (_: Exception) {
        null
    }
}

/** Vorschau eines angehängten Bildes (Klick auf den Chip). */
object ImagePreview {
    private const val MAX_WIDTH = 900
    private const val MAX_HEIGHT = 650

    fun show(project: Project, ref: ImageRef) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val image = ImageStore.load(project, ref)
            ApplicationManager.getApplication().invokeLater({
                if (image == null) {
                    CodeCommandAction.notify(project, "Bild nicht mehr vorhanden: ${ref.label}")
                    return@invokeLater
                }
                val scale = min(1.0, min(JBUI.scale(MAX_WIDTH).toDouble() / image.width, JBUI.scale(MAX_HEIGHT).toDouble() / image.height))
                val shown: Image = if (scale < 1.0) {
                    image.getScaledInstance((image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), Image.SCALE_SMOOTH)
                } else image
                val content = JBScrollPane(JBLabel(ImageIcon(shown))).apply { border = JBUI.Borders.empty() }
                JBPopupFactory.getInstance().createComponentPopupBuilder(content, null)
                    .setTitle(ref.label)
                    .setMovable(true)
                    .setResizable(true)
                    .setRequestFocus(true)
                    .setCancelOnClickOutside(true)
                    .createPopup()
                    .showCenteredInCurrentWindow(project)
            }, ModalityState.defaultModalityState(), project.disposed)
        }
    }
}
