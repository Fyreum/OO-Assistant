package oo.assistant.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import oo.assistant.chat.QuestionResponse
import oo.assistant.chat.UserQuestions

/**
 * Rückfragen an den Nutzer mit vorgegebenen Antwortoptionen (plus freier Antwort).
 * Der Lauf wartet, bis der Nutzer antwortet, überspringt oder abbricht. In allen Modi erlaubt.
 */
class AskUserTool : AgentTool {
    override val name = NAME
    override val access = ToolAccess.READ
    override val description = """
        Ask the user 1-4 clarifying questions with predefined answer options and wait for the answers.
        Use it when requirements are ambiguous, when several reasonable approaches exist and the choice matters,
        or before larger changes whose direction is unclear. Do not ask for things you can find out with the read tools,
        and do not ask for permission to continue. Put the recommended option first and append " (Empfohlen)" to its label.
        The user can always type a custom answer, so do not add an "Other" option. Write in the user's language.
    """.trimIndent().replace('\n', ' ')

    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("questions") {
                put("type", "array")
                put("description", "1-${UserQuestions.MAX_QUESTIONS} questions, shown one after another.")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("question") {
                            put("type", "string")
                            put("description", "The complete question, ending with a question mark.")
                        }
                        putJsonObject("header") {
                            put("type", "string")
                            put("description", "Very short label shown above the question (max 12 chars), e.g. \"Datenbank\", \"Vorgehen\".")
                        }
                        putJsonObject("options") {
                            put("type", "array")
                            put("description", "${UserQuestions.MIN_OPTIONS}-${UserQuestions.MAX_OPTIONS} distinct choices.")
                            putJsonObject("items") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("label") {
                                        put("type", "string")
                                        put("description", "Concise choice text (1-5 words).")
                                    }
                                    putJsonObject("description") {
                                        put("type", "string")
                                        put("description", "What this choice means or implies (one short sentence).")
                                    }
                                }
                                putJsonArray("required") { add(JsonPrimitive("label")); add(JsonPrimitive("description")) }
                                put("additionalProperties", false)
                            }
                        }
                        putJsonObject("multiSelect") {
                            put("type", "boolean")
                            put("description", "true if several options may be chosen together.")
                        }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("question")); add(JsonPrimitive("header")); add(JsonPrimitive("options")); add(JsonPrimitive("multiSelect"))
                    }
                    put("additionalProperties", false)
                }
            }
        }
        putJsonArray("required") { add(JsonPrimitive("questions")) }
        put("additionalProperties", false)
    }

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val questions = UserQuestions.parse(args)
        val response = ctx.askUser(questions)
        val summary = when (response) {
            is QuestionResponse.Answered -> "beantwortet"
            QuestionResponse.Skipped -> "übersprungen"
            QuestionResponse.Unavailable -> "nicht verfügbar"
        }
        return ToolResult(UserQuestions.format(questions, response), summary = summary)
    }

    override fun describeCall(args: JsonObject): String =
        (args["questions"] as? JsonArray).orEmpty().mapNotNull { q ->
            runCatching { (q.jsonObject["header"] as? JsonPrimitive)?.contentOrNull }.getOrNull()
        }.joinToString(", ")

    companion object {
        const val NAME = "ask_user"
    }
}
