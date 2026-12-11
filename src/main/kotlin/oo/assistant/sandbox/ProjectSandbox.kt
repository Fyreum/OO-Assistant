package oo.assistant.sandbox

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.ManagedPolicy
import oo.assistant.settings.ProjectAssistantSettings
import oo.assistant.settings.toPatternList
import java.nio.file.Path

/**
 * Projektbezogener Zugriffsschutz. Jeder Dateizugriff jedes Tools, jeder Anhang und jeder
 * Diff für Commit-Messages läuft hier durch.
 */
@Service(Service.Level.PROJECT)
class ProjectSandbox(private val project: Project) {

    @Volatile
    private var cachedKey: String? = null

    @Volatile
    private var cachedPolicy: PathPolicy? = null

    fun policy(): PathPolicy {
        val base = project.basePath ?: throw AccessDeniedException("Projekt hat keinen Basisordner.")
        val app = AssistantSettings.get()
        val proj = ProjectAssistantSettings.get(project)
        val key = listOf(base, app.denyPatterns, app.writeDenyPatterns, proj.denyPatterns, proj.writeDenyPatterns).joinToString("\u0000")
        cachedPolicy?.let { if (cachedKey == key) return it }
        // Managed zuerst, damit Nutzer-Negationen (!) sie nicht aufheben können: Managed wird separat ans Ende gestellt.
        val userDeny = app.denyPatterns.orEmpty().toPatternList() + proj.denyPatterns.orEmpty().toPatternList()
        val deny = GlobRules(userDeny + ManagedPolicy.DENY_PATTERNS)
        val userWriteDeny = app.writeDenyPatterns.orEmpty().toPatternList() + proj.writeDenyPatterns.orEmpty().toPatternList()
        val writeDeny = GlobRules(userWriteDeny + ManagedPolicy.WRITE_DENY_PATTERNS)
        val policy = PathPolicy(Path.of(base), deny, writeDeny)
        cachedPolicy = policy
        cachedKey = key
        return policy
    }

    fun relativePath(file: VirtualFile): String = policy().relative(file.toNioPathOrNull() ?: Path.of(file.path))

    fun isReadAllowed(file: VirtualFile): Boolean {
        val nio = file.toNioPathOrNull() ?: return false
        return try {
            policy().isReadAllowed(nio, file.isDirectory)
        } catch (_: AccessDeniedException) {
            false
        }
    }

    fun findForRead(input: String): VirtualFile {
        val path = policy().resolveForRead(input)
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw ToolInputException("Datei nicht gefunden: ${policy().relative(path)}")
    }

    fun resolveForWrite(input: String): Path = policy().resolveForWrite(input)

    companion object {
        fun get(project: Project): ProjectSandbox = project.service()
    }
}

class ToolInputException(message: String) : RuntimeException(message)

fun VirtualFile.toNioPathOrNull(): Path? = try {
    if (isInLocalFileSystem) toNioPath() else null
} catch (_: UnsupportedOperationException) {
    null
}
