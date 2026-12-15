package oo.assistant.tools

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import oo.assistant.tools.read.FileStructureTool
import oo.assistant.tools.read.FindFilesTool
import oo.assistant.tools.read.FindImplementationsTool
import oo.assistant.tools.read.FindUsagesTool
import oo.assistant.tools.read.GetOpenEditorsTool
import oo.assistant.tools.read.GetProblemsTool
import oo.assistant.tools.read.GoToDefinitionTool
import oo.assistant.tools.read.ListDirectoryTool
import oo.assistant.tools.read.ReadFileTool
import oo.assistant.tools.read.ReadSymbolTool
import oo.assistant.tools.read.SearchInFileTool
import oo.assistant.tools.read.SearchSymbolTool
import oo.assistant.tools.read.SearchTextTool
import oo.assistant.tools.write.DeleteFileTool
import oo.assistant.tools.write.EditFileTool
import oo.assistant.tools.write.InsertCodeTool
import oo.assistant.tools.write.MoveFileTool
import oo.assistant.tools.write.ReformatCodeTool
import oo.assistant.tools.write.RenameSymbolTool
import oo.assistant.tools.write.ReplaceSymbolTool
import oo.assistant.tools.write.WriteFileTool

/**
 * Alle Tools in fester, alphabetischer Reihenfolge. Die Definitionen sind über alle Modi identisch,
 * damit der Cache-Präfix stabil bleibt – die Modus-Policy greift erst bei der Ausführung.
 */
object ToolRegistry {
    private val LOG = logger<ToolRegistry>()

    private val core: List<AgentTool> = listOf(
        ReadFileTool(), ReadSymbolTool(), SearchInFileTool(), FileStructureTool(), ListDirectoryTool(), FindFilesTool(),
        SearchTextTool(), SearchSymbolTool(), GoToDefinitionTool(), FindUsagesTool(), FindImplementationsTool(),
        GetProblemsTool(), GetOpenEditorsTool(), GetPendingChangesTool(),
        EditFileTool(), ReplaceSymbolTool(), InsertCodeTool(), WriteFileTool(), DeleteFileTool(), MoveFileTool(),
        RenameSymbolTool(), ReformatCodeTool(),
        AskUserTool(), RunSubagentsTool(),
    )

    fun tools(project: Project): List<AgentTool> {
        val extra = AgentToolProvider.EP_NAME.extensionList.flatMap { provider ->
            try {
                provider.tools(project)
            } catch (e: Exception) {
                LOG.warn("Tool-Provider ${provider.javaClass.name} fehlgeschlagen", e)
                emptyList()
            }
        }
        return (core + extra).distinctBy { it.name }.sortedBy { it.name }
    }

    fun definitions(tools: List<AgentTool>): JsonArray = JsonArray(tools.map { tool ->
        buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", tool.name)
                put("description", tool.description + when (tool.access) {
                    ToolAccess.WRITE -> " [Code and Orchestrate mode only]"
                    ToolAccess.DELEGATE -> " [Analyze and Orchestrate mode only]"
                    ToolAccess.READ -> ""
                })
                put("parameters", tool.inputSchema)
            }
        }
    })
}
