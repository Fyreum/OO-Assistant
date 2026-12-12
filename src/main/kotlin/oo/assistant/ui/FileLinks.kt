package oo.assistant.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path

/**
 * Öffnet Links aus dem Chat: `oo-file:pfad:zeile`, relative Pfade (`pfad#L12`) oder Web-Links (nach Rückfrage).
 * Andere Schemata (`javascript:`, `file:`, `mailto:` …) werden ignoriert.
 */
object FileLinks {
    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val DRIVE = Regex("^[a-zA-Z]:[\\\\/]")

    fun open(project: Project, href: String) {
        val link = href.trim()
        if (link.startsWith("http://", ignoreCase = true) || link.startsWith("https://", ignoreCase = true)) {
            openExternal(project, link)
            return
        }
        var target = if (link.startsWith("oo-file:")) link.removePrefix("oo-file:") else link
        var line: Int? = null
        Regex("#L(\\d+)").find(target)?.let { line = it.groupValues[1].toIntOrNull(); target = target.substring(0, it.range.first) }
        Regex(":(\\d+)(?:[-–]\\d+)?$").find(target)?.let { line = it.groupValues[1].toIntOrNull(); target = target.substring(0, it.range.first) }
        target = target.removePrefix("./")
        // Nach Abzug der Zeilenangabe darf kein Schema übrig bleiben (Laufwerksbuchstaben unterliegen der Root-Prüfung)
        if (target.isBlank() || (SCHEME.containsMatchIn(target) && !DRIVE.containsMatchIn(target))) return
        if (target.startsWith("//") || target.startsWith("\\\\")) return
        val base = project.basePath ?: return
        val root = try {
            Path.of(base).normalize()
        } catch (_: Exception) {
            return
        }
        val path = try {
            root.resolve(target).normalize()
        } catch (_: Exception) {
            return
        }
        if (!path.startsWith(root)) return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return
        OpenFileDescriptor(project, file, ((line ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
    }

    /** Web-Links nur nach Bestätigung mit vollständiger URL öffnen (Links stammen aus Modellantworten). */
    private fun openExternal(project: Project, url: String) {
        val shown = if (url.length > MAX_SHOWN) url.take(MAX_SHOWN) + "…" else url
        val choice = Messages.showOkCancelDialog(
            project,
            "Diese Adresse stammt aus einer Modellantwort und wird im Browser geöffnet:\n\n$shown",
            "Externen Link öffnen?",
            "Öffnen",
            "Abbrechen",
            Messages.getQuestionIcon(),
        )
        if (choice == Messages.OK) BrowserUtil.browse(url)
    }

    private const val MAX_SHOWN = 2000
}
