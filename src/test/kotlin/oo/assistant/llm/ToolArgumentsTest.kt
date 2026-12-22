package oo.assistant.llm

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolArgumentsTest {
    @Test
    fun `valid objects keep their content`() {
        val raw = """{"path":"a.php","n":-1.50,"list":[1,true,null,"x"],"o":{"q":"\"ä\""}}"""
        assertEquals(raw, ToolArguments.normalize(raw))
        assertEquals("{}", ToolArguments.normalize(" "))
        assertEquals("""{"a":1}""", ToolArguments.normalize("{ \"a\" : 1 }"))
    }

    @Test
    fun `incomplete or non object arguments are rejected`() {
        for (raw in listOf("{", """{"a":"b""", """{"a":"b"""" , "[]", "\"x\"", "null", """{"a":1}{"b":2}""")) {
            assertNull(raw, ToolArguments.normalize(raw))
            assertEquals("{}", ToolArguments.sendable(raw))
        }
    }

    /** Unser Parser nimmt Strings ohne Anführungszeichen an, der Proxy nicht. */
    @Test
    fun `lenient json becomes strictly valid`() {
        val normalized = ToolArguments.normalize("{path:src/a.php, line:042}")!!
        assertEquals("""{"path":"src/a.php","line":"042"}""", normalized)
        Json.parseToJsonElement(normalized)
        assertEquals(normalized, ToolArguments.normalize(normalized))
    }
}
