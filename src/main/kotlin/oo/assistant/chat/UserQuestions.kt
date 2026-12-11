package oo.assistant.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import oo.assistant.sandbox.ToolInputException

/** Antwortoption einer Rückfrage. */
data class QuestionOption(val label: String, val description: String? = null)

/** Eine Rückfrage des Modells an den Nutzer (Aufbau wie AskUserQuestion in Claude Code / T3 Code). */
data class UserQuestion(
    val question: String,
    /** Kurzes Stichwort (max. ~12 Zeichen), wird als Überschrift der Karte gezeigt. */
    val header: String,
    val options: List<QuestionOption>,
    val multiSelect: Boolean = false,
)

/** Antwort auf eine einzelne Frage: gewählte Optionen und/oder eigener Text. */
data class QuestionAnswer(val selected: List<String>, val custom: String? = null) {
    val isEmpty: Boolean get() = selected.isEmpty() && custom.isNullOrBlank()

    /** Anzeigetext, z. B. „Option A, Option B“ oder der eigene Text. */
    val text: String
        get() = (selected + listOfNotNull(custom?.trim()?.takeIf { it.isNotEmpty() })).joinToString(", ")
}

sealed interface QuestionResponse {
    data class Answered(val answers: List<QuestionAnswer>) : QuestionResponse
    /** Nutzer hat die Rückfrage übersprungen – das Modell soll mit Annahmen weitermachen. */
    data object Skipped : QuestionResponse
    /** Keine UI vorhanden (z. B. in Tests). */
    data object Unavailable : QuestionResponse
}

/** Eine offene Rückfrage, auf die der Agentenlauf wartet. */
class PendingQuestion(val id: String, val questions: List<UserQuestion>)

/** Parsen der Tool-Argumente und Formatieren/Zurücklesen des Tool-Ergebnisses. */
object UserQuestions {
    const val MAX_QUESTIONS = 4
    const val MIN_OPTIONS = 2
    const val MAX_OPTIONS = 6

    fun parse(args: JsonObject): List<UserQuestion> {
        val list = args["questions"] as? JsonArray ?: throw ToolInputException("Parameter 'questions' fehlt (Array mit 1-$MAX_QUESTIONS Fragen).")
        if (list.isEmpty() || list.size > MAX_QUESTIONS) throw ToolInputException("'questions' muss 1-$MAX_QUESTIONS Fragen enthalten.")
        return list.mapIndexed { i, element ->
            val q = element as? JsonObject ?: throw ToolInputException("questions[$i] muss ein Objekt sein.")
            val question = q.string("question")?.trim().orEmpty()
            if (question.isEmpty()) throw ToolInputException("questions[$i].question fehlt.")
            val header = q.string("header")?.trim()?.takeIf { it.isNotEmpty() } ?: "Frage ${i + 1}"
            val options = (q["options"] as? JsonArray).orEmpty().mapIndexedNotNull { j, o ->
                when (o) {
                    is JsonObject -> o.string("label")?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { QuestionOption(it, o.string("description")?.trim()?.takeIf { d -> d.isNotEmpty() }) }
                        ?: throw ToolInputException("questions[$i].options[$j].label fehlt.")
                    is JsonPrimitive -> o.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { QuestionOption(it) }
                    else -> null
                }
            }.distinctBy { it.label }
            if (options.size < MIN_OPTIONS || options.size > MAX_OPTIONS) {
                throw ToolInputException("questions[$i].options muss $MIN_OPTIONS-$MAX_OPTIONS verschiedene Optionen enthalten. Eine Option für eigene Antworten ist nicht nötig (gibt es automatisch).")
            }
            val multi = (q["multiSelect"] as? JsonPrimitive)?.booleanOrNull ?: false
            UserQuestion(question, header.take(30), options, multi)
        }
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    const val SKIPPED_TEXT = "The user skipped these questions without answering. Continue with your best judgment and state your " +
        "assumptions explicitly, or ask in plain text if you really cannot proceed."

    /** Ergebnis für das Modell. Das Format wird von [parseAnswers] für die Anzeige im Verlauf zurückgelesen. */
    fun format(questions: List<UserQuestion>, response: QuestionResponse): String = when (response) {
        QuestionResponse.Skipped -> SKIPPED_TEXT
        QuestionResponse.Unavailable -> "Questions cannot be shown in this environment. Continue with your best judgment."
        is QuestionResponse.Answered -> buildString {
            append("The user answered your questions:\n")
            questions.forEachIndexed { i, q ->
                val a = response.answers.getOrNull(i)
                append("Q").append(i + 1).append(" (").append(q.header).append("): ").append(q.question.replace('\n', ' ')).append('\n')
                append("A").append(i + 1).append(": ")
                when {
                    a == null || a.isEmpty -> append("(no answer)")
                    else -> {
                        if (a.selected.isNotEmpty()) append(a.selected.joinToString(", "))
                        val custom = a.custom?.trim()?.takeIf { it.isNotEmpty() }
                        if (custom != null) {
                            if (a.selected.isNotEmpty()) append(" + ")
                            append("custom answer: ").append(custom.replace("\n", "\n    "))
                        }
                    }
                }
                append('\n')
            }
            append("Continue with these answers in mind.")
        }
    }

    /** Liest die Antworten aus einem Tool-Ergebnis zurück (Index → Anzeigetext). Leer, wenn nicht beantwortet. */
    fun parseAnswers(result: String): Map<Int, String> {
        val answers = LinkedHashMap<Int, String>()
        var current: Int? = null
        for (line in result.lines()) {
            val m = ANSWER.matchEntire(line)
            when {
                m != null -> {
                    current = m.groupValues[1].toInt() - 1
                    answers[current] = m.groupValues[2].replace("custom answer: ", "")
                }
                current != null && line.startsWith("    ") -> answers[current] = answers[current] + "\n" + line.removePrefix("    ")
                else -> current = null
            }
        }
        return answers
    }

    private val ANSWER = Regex("^A(\\d+): (.*)$")
}
