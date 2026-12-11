package oo.assistant.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import oo.assistant.settings.ProjectAssistantSettings
import java.nio.file.Path

object RulesFile {
    private val TEMPLATE = """
        # Projektregeln für OO-Assistant

        Diese Datei wird in jeden Chat dieses Projekts als Regelwerk eingelesen.

        ## Architektur
        - (z. B. Schichten, wichtige Module, wo neue Klassen hingehören)

        ## Code-Stil
        - (z. B. PSR-12, strict_types, Typdeklarationen, Namenskonventionen)

        ## Tests
        - (z. B. PHPUnit, wo Tests liegen, was getestet werden muss)

        ## Verboten / Vorsicht
        - (z. B. keine Änderungen an Migrationen, Legacy-Ordner nicht anfassen)

        ## Commit
        - (z. B. Ticketnummer aus dem Branchnamen voranstellen)
    """.trimIndent() + "\n"

    fun openOrCreate(project: Project) {
        val base = project.basePath ?: return
        val rel = ProjectAssistantSettings.get(project).rulesPath?.takeIf { it.isNotBlank() } ?: ".oo-assistant/rules.md"
        val path = Path.of(base).resolve(rel)
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        if (file == null) {
            WriteCommandAction.writeCommandAction(project).withName("Regeldatei anlegen").run<java.io.IOException> {
                val dir = VfsUtil.createDirectoryIfMissing(path.parent.toString().replace('\\', '/')) ?: return@run
                file = dir.createChildData(this, path.fileName.toString()).also { VfsUtil.saveText(it, TEMPLATE) }
            }
        }
        file?.let { OpenFileDescriptor(project, it).navigate(true) }
    }
}
