package oo.assistant.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import oo.assistant.agent.SubagentReports
import oo.assistant.agent.SubagentTask
import oo.assistant.settings.AssistantSettingsState

/**
 * Analyse-Modus: verteilt Teilaufgaben an Sub-Agenten mit eigenem Kontext und liefert deren Berichte zurück.
 * Die Ausführung steckt im [oo.assistant.agent.SubagentLauncher] aus dem [ToolContext].
 */
class RunSubagentsTool : AgentTool {
    override val name = NAME
    override val access = ToolAccess.DELEGATE
    override val description = """
        Run 1-${SubagentTask.MAX_TASKS} subagents in parallel. Each gets a fresh context with the read-only tools and works on
        one focused part of an analysis. kind "investigate": examine an area and report findings with path:line, scenario and
        evidence plus notes on architecture and coverage. kind "verify": try to refute a finding and return a verdict
        (bestätigt/widerlegt/unklar). Subagents see nothing of this conversation: make every instruction self-contained
        (entry points with path:line, what is already known, the concrete questions and checks). Put all tasks of one round
        into a single call. Returns one report per task.
    """.trimIndent().replace('\n', ' ')

    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("tasks") {
                put("type", "array")
                put("description", "1-${SubagentTask.MAX_TASKS} independent, non-overlapping tasks.")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("title") {
                            put("type", "string")
                            put("description", "Short German title of the area or finding (max 80 chars), shown to the user.")
                        }
                        putJsonObject("kind") {
                            put("type", "string")
                            putJsonArray("enum") { add(JsonPrimitive("investigate")); add(JsonPrimitive("verify")) }
                            put("description", "investigate = examine an area; verify = try to refute a finding.")
                        }
                        putJsonObject("instructions") {
                            put("type", "string")
                            put("description", "Self-contained brief: goal, context already known, concrete checks or the claim to verify.")
                        }
                        putJsonObject("focus") {
                            put("type", "string")
                            put("description", "Optional entry points to start with, e.g. \"src/Checkout/PaymentController.php:120, src/Order/\".")
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("title")); add(JsonPrimitive("kind")); add(JsonPrimitive("instructions")) }
                    put("additionalProperties", false)
                }
            }
        }
        putJsonArray("required") { add(JsonPrimitive("tasks")) }
        put("additionalProperties", false)
    }

    override fun maxResultChars(settings: AssistantSettingsState): Int = SubagentReports.BUDGET + 4000

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val launcher = ctx.subagents
            ?: return ToolResult.error("run_subagents ist hier nicht verfügbar. Bearbeite die Aufgabe selbst mit den lesenden Tools.")
        val tasks = SubagentTask.parseAll(args)
        val started = System.currentTimeMillis()
        val results = launcher.run(tasks)
        val duration = System.currentTimeMillis() - started
        return ToolResult(SubagentReports.format(results), isError = results.all { it.failed }, summary = SubagentReports.summary(results, duration))
    }

    override fun describeCall(args: JsonObject): String =
        (args["tasks"] as? JsonArray).orEmpty().mapNotNull { t ->
            ((t as? JsonObject)?.get("title") as? JsonPrimitive)?.contentOrNull
        }.joinToString(", ")

    companion object {
        const val NAME = "run_subagents"
    }
}
