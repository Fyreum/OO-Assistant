package oo.assistant.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import java.time.LocalDate

/** Speichert den Abschlussbericht des Analyse-Modus als Markdown-Datei (Nutzeraktion, nicht der Agent). */
object ReportExport {
    private val LOG = logger<ReportExport>()

    /** Muss im EDT laufen: zeigt den Speichern-Dialog, schreibt die Datei und öffnet sie im Editor. */
    fun save(project: Project, markdown: String) {
        val descriptor = FileSaverDescriptor("Analysebericht speichern", "Bericht als Markdown-Datei speichern", "md")
        val baseDir = project.basePath?.let { LocalFileSystem.getInstance().refreshAndFindFileByPath(it) }
        val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(baseDir, fileName(markdown, LocalDate.now())) ?: return
        try {
            val file = WriteCommandAction.writeCommandAction(project).withName("Analysebericht speichern").compute<com.intellij.openapi.vfs.VirtualFile?, Exception> {
                val vf = target.getVirtualFile(true) ?: return@compute null
                VfsUtil.saveText(vf, markdown.trimEnd() + "\n")
                vf
            }
            if (file == null) {
                Messages.showErrorDialog(project, "Datei konnte nicht angelegt werden: ${target.file}", "OO Assistant")
                return
            }
            FileEditorManager.getInstance(project).openFile(file, true)
        } catch (e: Exception) {
            LOG.warn("Bericht konnte nicht gespeichert werden", e)
            Messages.showErrorDialog(project, "Bericht konnte nicht gespeichert werden: ${e.message ?: e.javaClass.simpleName}", "OO Assistant")
        }
    }

    /** `Analyse-<Datum>-<thema>.md`; das Thema stammt aus der Überschrift `# Analyse: …`. */
    internal fun fileName(markdown: String, date: LocalDate): String {
        val heading = markdown.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")?.substringAfter(':', "")?.trim().orEmpty()
        val slug = heading.lowercase()
            .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_SLUG).trimEnd('-')
        return "Analyse-$date" + (if (slug.isNotEmpty()) "-$slug" else "") + ".md"
    }

    private const val MAX_SLUG = 40
}
