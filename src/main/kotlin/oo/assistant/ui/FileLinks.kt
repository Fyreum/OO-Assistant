package oo.assistant.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path

/** Öffnet Links aus dem Chat: `oo-file:pfad:zeile`, relative Pfade (`pfad#L12`) oder Web-Links. */
object FileLinks {
    fun open(project: Project, href: String) {
        if (href.startsWith("http://") || href.startsWith("https://")) {
            BrowserUtil.browse(href)
            return
        }
        var target = href.removePrefix("oo-file:").removePrefix("file://").removePrefix("./")
        var line: Int? = null
        Regex("#L(\\d+)").find(target)?.let { line = it.groupValues[1].toIntOrNull(); target = target.substring(0, it.range.first) }
        Regex(":(\\d+)$").find(target)?.let { line = it.groupValues[1].toIntOrNull(); target = target.substring(0, it.range.first) }
        val base = project.basePath ?: return
        val path = try {
            Path.of(base).resolve(target).normalize()
        } catch (_: Exception) {
            return
        }
        if (!path.startsWith(Path.of(base))) return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return
        OpenFileDescriptor(project, file, ((line ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
    }
}
