package oo.assistant.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.ProjectAssistantSettings
import java.nio.file.Files

object RulesFile {
    private val TEMPLATE = """
        # Projektregeln für OO Assistant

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

    /** Vom Nutzer ausgelöst: Regeldatei öffnen bzw. mit Vorlage anlegen – nur innerhalb des Projekts. */
    fun openOrCreate(project: Project) {
        val rel = ProjectAssistantSettings.get(project).rulesPath?.takeIf { it.isNotBlank() }?.trim() ?: DEFAULT_PATH
        openOrCreateProjectFile(project, rel, TEMPLATE, "Regeldatei")
    }

    /**
     * Vom Nutzer ausgelöst: Datei unter `.oo-assistant/` (Regel, Prompt …) öffnen bzw. mit [template] anlegen.
     * Lage im Projekt, Deny-List und Symlinks werden geprüft; der Schreibschutz für `.oo-assistant/` gilt
     * nur für den Agenten, nicht für diese Nutzeraktion.
     */
    fun openOrCreateProjectFile(project: Project, rel: String, template: String, kind: String) {
        if (project.basePath == null) return
        val sandbox = ProjectSandbox.get(project)
        val path = try {
            val policy = sandbox.policy()
            // Lage im Projekt, Deny-List und Symlinks prüfen (der Pfad stammt aus der teilbaren Projektkonfiguration).
            val resolved = policy.resolveForRead(rel)
            if (policy.relative(resolved).isEmpty() || Files.isDirectory(resolved)) {
                throw AccessDeniedException("'$rel' ist keine Datei.")
            }
            // Neu anlegen nur, wo auch Schreiben erlaubt ist (der Schreibschutz für Regeldateien gilt
            // nur für den Agenten, nicht für diese Nutzeraktion).
            if (!Files.exists(resolved)) sandbox.resolveRulesFileForUser(rel)
            resolved
        } catch (e: AccessDeniedException) {
            Messages.showErrorDialog(project, "$kind '$rel' kann nicht geöffnet oder angelegt werden:\n${e.message}", "OO Assistant")
            return
        }
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        if (file == null) {
            WriteCommandAction.writeCommandAction(project).withName("$kind anlegen").run<java.io.IOException> {
                val dir = VfsUtil.createDirectoryIfMissing(path.parent.toString().replace('\\', '/')) ?: return@run
                file = dir.createChildData(this, path.fileName.toString()).also { VfsUtil.saveText(it, template) }
            }
        }
        file?.let { OpenFileDescriptor(project, it).navigate(true) }
    }

    private const val DEFAULT_PATH = ".oo-assistant/rules.md"
}
