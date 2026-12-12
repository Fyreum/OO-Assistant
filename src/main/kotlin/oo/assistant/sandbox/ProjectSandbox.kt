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
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Projektbezogener Zugriffsschutz. Jeder Dateizugriff jedes Tools, jeder Anhang und jeder
 * Diff für Commit-Messages läuft hier durch.
 */
@Service(Service.Level.PROJECT)
class ProjectSandbox(private val project: Project) {

    /** Schlüssel (Einstellungen) und Richtlinie gemeinsam, damit beide immer zusammenpassen. */
    @Volatile
    private var cached: Pair<String, PathPolicy>? = null

    /** Zuletzt gelesene `.aiignore` (Stempel → Muster); neu gelesen nur bei geändertem Stempel. */
    @Volatile
    private var aiIgnoreCache: Pair<String, List<String>> = "" to emptyList()

    fun policy(): PathPolicy {
        val base = project.basePath ?: throw AccessDeniedException("Projekt hat keinen Basisordner.")
        val app = AssistantSettings.get()
        val proj = ProjectAssistantSettings.get(project)
        val aiIgnore = aiIgnore(base)
        val key = listOf(
            base, app.denyPatterns, app.writeDenyPatterns, proj.denyPatterns, proj.writeDenyPatterns,
            proj.rulesPath, proj.readAgentsMd.toString(), aiIgnore.first,
        ).joinToString("\u0000")
        cached?.let { (cachedKey, cachedPolicy) -> if (cachedKey == key) return cachedPolicy }
        val policy = buildPolicy(base, forUserRulesFile = false, aiIgnore.second)
        cached = key to policy
        return policy
    }

    /**
     * Muster aus `<Projekt>/.aiignore` (gitignore-Syntax, kompatibel zum JetBrains AI Assistant) als eigene
     * Deny-Ebene. Sie kann nur zusätzlich sperren – ein `!` darin hebt keine Sperre anderer Ebenen auf.
     * Gelesen wird der Stand im Editor (auch ungespeichert), damit neue Sperren sofort greifen.
     * Der Stempel kommt aus dem VFS (ohne Plattenzugriff), der Inhalt wird nur bei Änderung neu gelesen.
     */
    private fun aiIgnore(base: String): Pair<String, List<String>> {
        val vf = try {
            LocalFileSystem.getInstance().findFileByNioFile(Path.of(base, AI_IGNORE))
        } catch (_: InvalidPathException) {
            null
        }
        if (vf == null || !vf.isValid || vf.isDirectory) return "" to emptyList()
        val doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getCachedDocument(vf)
        val stamp = "${vf.modificationStamp}/${vf.length}/${doc?.modificationStamp}"
        aiIgnoreCache.let { if (it.first == stamp) return it }
        val text = try {
            when {
                doc != null -> doc.immutableCharSequence.toString()
                vf.length > MAX_AI_IGNORE_BYTES -> ""
                else -> com.intellij.openapi.vfs.VfsUtilCore.loadText(vf)
            }
        } catch (_: Exception) {
            ""
        }
        val result = stamp to text.take(MAX_AI_IGNORE_BYTES).toPatternList()
        aiIgnoreCache = result
        return result
    }

    /**
     * Nur für die vom Nutzer ausgelöste Aktion „Regeldatei öffnen/anlegen“: wie [resolveForWrite], aber
     * der Schreibschutz für Regeldateien (`.oo-assistant/`, konfigurierte Regeldatei) gilt hier nicht –
     * er richtet sich gegen den Agenten. Alle übrigen Sperren (Deny-List, `.git/`, `.idea/` …) bleiben.
     */
    fun resolveRulesFileForUser(input: String): Path {
        val base = project.basePath ?: throw AccessDeniedException("Projekt hat keinen Basisordner.")
        return buildPolicy(base, forUserRulesFile = true, aiIgnore(base).second).resolveForWrite(input)
    }

    private fun buildPolicy(base: String, forUserRulesFile: Boolean, aiIgnorePatterns: List<String>): PathPolicy {
        val app = AssistantSettings.get()
        val proj = ProjectAssistantSettings.get(project)
        // Ebenen getrennt auswerten (firmenweit, global, Projekt, .aiignore): gesperrt, sobald eine Ebene sperrt.
        // Ein `!` wirkt nur innerhalb der eigenen Ebene – die über das Repository teilbaren
        // Projekt-Muster können so weder globale noch firmenweite Sperren aufheben.
        val deny = GlobRules.layered(
            ManagedPolicy.DENY_PATTERNS,
            app.denyPatterns.orEmpty().toPatternList(),
            proj.denyPatterns.orEmpty().toPatternList(),
            aiIgnorePatterns,
        )
        val managedWriteDeny = if (forUserRulesFile) {
            ManagedPolicy.WRITE_DENY_PATTERNS - ManagedPolicy.RULES_WRITE_DENY_PATTERNS.toSet()
        } else {
            ManagedPolicy.WRITE_DENY_PATTERNS
        }
        val rulesWriteDeny = if (forUserRulesFile) emptyList() else rulesFilePatterns(Path.of(base), proj.rulesPath, proj.readAgentsMd)
        val writeDeny = GlobRules.layered(
            managedWriteDeny,
            rulesWriteDeny,
            app.writeDenyPatterns.orEmpty().toPatternList(),
            proj.writeDenyPatterns.orEmpty().toPatternList(),
        )
        return PathPolicy(Path.of(base), deny, writeDeny)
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

    /**
     * Normalisiert [rel] relativ zum Projekt-Root – ohne Deny-Prüfung, nur für vom Nutzer ausgelöste
     * Aktionen (z. B. Review: Änderung verwerfen). null, wenn der Pfad ungültig ist, außerhalb des
     * Projektordners liegt oder der Root selbst ist.
     */
    fun projectPath(rel: String): Path? {
        val base = project.basePath ?: return null
        val input = rel.trim()
        if (input.isEmpty() || input.startsWith("\\\\") || input.startsWith("//")) return null
        return try {
            val root = Path.of(base).toAbsolutePath().normalize()
            val p = Path.of(input)
            val candidate = (if (p.isAbsolute) p else root.resolve(p)).toAbsolutePath().normalize()
            candidate.takeIf { it.startsWith(root) && it != root }
        } catch (_: InvalidPathException) {
            null
        }
    }

    companion object {
        /** Ausschlussdatei im Projekt-Root (wie beim JetBrains AI Assistant). */
        const val AI_IGNORE = ".aiignore"
        private const val MAX_AI_IGNORE_BYTES = 64 * 1024

        fun get(project: Project): ProjectSandbox = project.service()

        /**
         * Die eingelesenen Regeldateien (konfigurierte Regeldatei, ggf. AGENTS.md) sind für den Agenten
         * immer schreibgeschützt – sonst könnte er sich eine dauerhafte Prompt-Injection anlegen.
         */
        internal fun rulesFilePatterns(base: Path, rulesPath: String?, readAgentsMd: Boolean): List<String> = buildList {
            if (readAgentsMd) add("/AGENTS.md")
            val raw = rulesPath?.trim().orEmpty()
            if (raw.isEmpty()) return@buildList
            try {
                val root = base.toAbsolutePath().normalize()
                val p = Path.of(raw)
                val abs = (if (p.isAbsolute) p else root.resolve(p)).toAbsolutePath().normalize()
                if (abs.startsWith(root) && abs != root) add("/" + root.relativize(abs).toString().replace('\\', '/'))
            } catch (_: InvalidPathException) {
                // Ungültiger Pfad wird ohnehin nicht eingelesen.
            }
        }
    }
}

class ToolInputException(message: String) : RuntimeException(message)

fun VirtualFile.toNioPathOrNull(): Path? = try {
    if (isInLocalFileSystem) toNioPath() else null
} catch (_: UnsupportedOperationException) {
    null
}
