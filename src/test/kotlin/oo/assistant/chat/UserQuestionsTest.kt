package oo.assistant.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.ToolInputException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UserQuestionsTest {

    private fun args(json: String) = Json.parseToJsonElement(json) as JsonObject

    private val two = args("""{"questions":[
        {"question":"Welche DB?","header":"Datenbank","multiSelect":false,"options":[{"label":"MySQL (Empfohlen)","description":"wie bisher"},{"label":"Postgres","description":"neu"}]},
        {"question":"Welche Features?","header":"Features","multiSelect":true,"options":[{"label":"Cache","description":"x"},{"label":"Queue","description":"y"},{"label":"Mail","description":"z"}]}
    ]}""")

    @Test
    fun parsesQuestions() {
        val qs = UserQuestions.parse(two)
        assertEquals(2, qs.size)
        assertEquals("Datenbank", qs[0].header)
        assertEquals(listOf("MySQL (Empfohlen)", "Postgres"), qs[0].options.map { it.label })
        assertTrue(qs[1].multiSelect)
    }

    @Test(expected = ToolInputException::class)
    fun rejectsSingleOption() {
        UserQuestions.parse(args("""{"questions":[{"question":"?","header":"h","multiSelect":false,"options":[{"label":"a","description":"b"}]}]}"""))
    }

    @Test(expected = ToolInputException::class)
    fun rejectsTooManyQuestions() {
        val q = """{"question":"?","header":"h","multiSelect":false,"options":[{"label":"a","description":""},{"label":"b","description":""}]}"""
        UserQuestions.parse(args("""{"questions":[$q,$q,$q,$q,$q]}"""))
    }

    @Test
    fun formatsAndParsesAnswersBack() {
        val qs = UserQuestions.parse(two)
        val text = UserQuestions.format(qs, QuestionResponse.Answered(listOf(
            QuestionAnswer(listOf("Postgres")),
            QuestionAnswer(listOf("Cache", "Mail"), "und Logging\nmit Rotation"),
        )))
        assertTrue(text.contains("A1: Postgres"))
        val back = UserQuestions.parseAnswers("[#3] $text")
        assertEquals("Postgres", back[0])
        assertEquals("Cache, Mail + und Logging\nmit Rotation", back[1])
    }

    @Test
    fun skippedHasNoAnswers() {
        val text = UserQuestions.format(UserQuestions.parse(two), QuestionResponse.Skipped)
        assertTrue(UserQuestions.parseAnswers(text).isEmpty())
    }
}
