package oo.assistant.vcs

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.tools.AgentTool
import oo.assistant.tools.AgentToolProvider
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optString
import oo.assistant.tools.schema

/** VCS-Tools (nur verfügbar, wenn das VCS-Modul der IDE aktiv ist). */
class VcsToolsProvider : AgentToolProvider {
    override fun tools(project: Project): List<AgentTool> = listOf(VcsStatusTool(), VcsDiffTool())
}

class VcsStatusTool : AgentTool {
    override val name = "vcs_status"
    override val access = ToolAccess.READ
    override val description = "Lists locally changed files (VCS working copy changes, e.g. git status) with change type."
    override val inputSchema = schema { }
    override fun describeCall(args: JsonObject) = ""

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val manager = ChangeListManager.getInstance(ctx.project)
        val policy = ctx.sandbox.policy()
        // Nur Dateien im Projekt, die gelesen werden dürfen (inkl. Root- und Symlink-Prüfung);
        // Dateien weiterer VCS-Roots außerhalb des Projekts werden komplett weggelassen.
        fun allowedRel(path: String): String? {
            val nio = DiffCollector.toNioPath(path) ?: return null
            return if (policy.isReadAllowed(nio)) policy.relative(nio) else null
        }
        val lines = manager.allChanges.mapNotNull { change ->
            val path = (change.afterRevision ?: change.beforeRevision)?.file?.path ?: return@mapNotNull null
            val rel = allowedRel(path) ?: return@mapNotNull null
            "${change.type.name.lowercase()}\t$rel"
        }.sorted()
        val unversioned = manager.unversionedFilesPaths.mapNotNull { fp ->
            allowedRel(fp.path)?.let { "unversioned\t$it" }
        }.sorted().take(100)
        if (lines.isEmpty() && unversioned.isEmpty()) return@withContext ToolResult("Keine lokalen Änderungen.", summary = "sauber")
        ToolResult((lines + unversioned).joinToString("\n"), summary = "${lines.size + unversioned.size} Dateien")
    }
}

class VcsDiffTool : AgentTool {
    override val name = "vcs_diff"
    override val access = ToolAccess.READ
    override val description = "Shows the uncommitted diff (working copy vs. last commit) of a file, or of all changed files if no path is given."
    override val inputSchema = schema { string("path", "File path relative to project root (optional).", required = false) }
    override fun describeCall(args: JsonObject) = args.optString("path") ?: "alle"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val manager = ChangeListManager.getInstance(ctx.project)
        val policy = ctx.sandbox.policy()
        val target = args.optString("path")?.let { policy.relative(policy.resolveForRead(it)) }
        val changes = manager.allChanges.filter { change ->
            // Änderungen außerhalb des Projekts (weitere VCS-Roots) nie an den Agenten geben.
            val nio = DiffCollector.nioPathOf(change) ?: return@filter false
            if (!policy.isInsideRoot(nio)) return@filter false
            target == null || policy.relative(nio) == target
        }
        if (changes.isEmpty()) return@withContext ToolResult("Keine Änderungen${target?.let { " an $it" } ?: ""}.", summary = "keine")
        val text = DiffCollector.collect(ctx.project, changes)
        ToolResult(ToolSupport.truncate(text, ctx.settings.maxToolResultChars), summary = "${changes.size} Datei(en)")
    }
}
