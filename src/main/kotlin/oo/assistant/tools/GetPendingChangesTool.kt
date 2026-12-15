package oo.assistant.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import oo.assistant.changes.ChangeKind
import oo.assistant.vcs.UnifiedDiff

/**
 * Diff der Änderungen, die im Review auf Annahme warten (Stand vor der ersten Agent-Änderung → aktueller Inhalt) –
 * vor allem für den Orchestrator, der die Arbeit seiner Sub-Agenten prüft, ohne jede Datei neu zu lesen.
 */
class GetPendingChangesTool : AgentTool {
    override val name = "get_pending_changes"
    override val access = ToolAccess.READ
    override val description = """
        Returns the unified diff of the file changes waiting in the user's review (baseline = content before the first
        agent change that has not been accepted yet), with the subagents that changed each file. Use it to review the
        work of implementing subagents or your own edits. Pass paths to limit the output.
    """.trimIndent().replace('\n', ' ')
    override val inputSchema = schema {
        array("paths", "Optional: only these files (paths relative to the project root).", buildJsonObject { put("type", "string") }, required = false)
    }

    override fun describeCall(args: JsonObject): String =
        args.optArray("paths")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(", ").orEmpty().ifEmpty { "alle" }

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val wanted = args.optArray("paths")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(::normalize) }?.toSet().orEmpty()
        val changes = ctx.changes.pendingChanges().filter { wanted.isEmpty() || normalize(it.path) in wanted }
        if (changes.isEmpty()) {
            return ToolResult(if (wanted.isEmpty()) "Keine offenen Änderungen im Review." else "Keine offenen Änderungen an diesen Dateien.", summary = "keine")
        }
        val text = buildString {
            append(changes.size).append(" Datei(en) mit offenen Änderungen.\n")
            for (c in changes) {
                append("\n## ").append(c.path).append(" (").append(c.kind.label).append(", +").append(c.added).append(" −").append(c.removed)
                if (c.snapshot.authors.isNotEmpty()) append(", Sub-Agent: ").append(c.snapshot.authors.joinToString(", "))
                append(")\n")
                val before = if (c.snapshot.existed) c.snapshot.original else null
                val after = if (c.kind == ChangeKind.DELETED) null else c.current
                append(UnifiedDiff.create(c.path, before, after, maxLines = MAX_DIFF_LINES))
            }
        }
        val summary = "${changes.size} Datei(en) +${changes.sumOf { it.added }} −${changes.sumOf { it.removed }}"
        return ToolResult(ToolSupport.truncate(text, ctx.settings.maxToolResultChars, "Gib einzelne Dateien in 'paths' an."), summary = summary)
    }

    private fun normalize(path: String) = path.trim().replace('\\', '/').removePrefix("./").trim('/').lowercase()

    private companion object {
        const val MAX_DIFF_LINES = 400
    }
}
