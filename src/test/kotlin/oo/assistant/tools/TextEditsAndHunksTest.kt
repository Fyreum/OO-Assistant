package oo.assistant.tools

import oo.assistant.changes.LineHunks
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.write.TextEdits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TextEditsTest {
    private val source = """
        <?php
        class A
        {
            public function foo(): int
            {
                return 1;
            }

            public function bar(): int
            {
                return 1;
            }
        }
    """.trimIndent() + "\n"

    @Test
    fun `unique replacement`() {
        val out = TextEdits.apply(source, listOf(TextEdits.Edit("function foo(): int\n    {\n        return 1;", "function foo(): int\n    {\n        return 42;")))
        assertTrue(out.text.contains("return 42;"))
        assertEquals(1, out.replacements)
        assertEquals(1, out.text.split("return 1;").size - 1)
    }

    @Test
    fun `ambiguous match reports lines`() {
        try {
            TextEdits.apply(source, listOf(TextEdits.Edit("return 1;", "return 2;")))
            fail()
        } catch (e: ToolInputException) {
            assertTrue(e.message!!.contains("2x"))
            assertTrue(e.message!!.contains("6"))
        }
    }

    @Test
    fun `replace all`() {
        val out = TextEdits.apply(source, listOf(TextEdits.Edit("return 1;", "return 2;", replaceAll = true)))
        assertEquals(2, out.replacements)
        assertTrue(!out.text.contains("return 1;"))
    }

    @Test
    fun `fuzzy indentation fallback for whole lines`() {
        val out = TextEdits.apply(source, listOf(TextEdits.Edit("public function bar(): int\n{\n    return 1;\n}", "public function bar(): int\n    {\n        return 3;\n    }")))
        assertTrue(out.text.contains("return 3;"))
        assertTrue(out.notes.isNotEmpty())
    }

    @Test
    fun `not found gives hint`() {
        try {
            TextEdits.apply(source, listOf(TextEdits.Edit("public function baz()", "x")))
            fail()
        } catch (e: ToolInputException) {
            assertTrue(e.message!!.contains("nicht gefunden"))
        }
    }

    @Test
    fun `crlf in model input is normalized`() {
        val out = TextEdits.apply("a\nb\nc\n", listOf(TextEdits.Edit("a\r\nb", "x\r\ny")))
        assertEquals("x\ny\nc\n", out.text)
    }
}

class LineHunksTest {
    @Test
    fun `replace middle lines`() {
        val target = "a\nB\nC\nd\n"
        val source = "a\nb\nd\n"
        // Ziel-Zeilen 1..3 (B, C) durch Quelle Zeile 1 (b) ersetzen
        assertEquals("a\nb\nd\n", LineHunks.replaceLines(target, 1, 3, source, 1, 2))
    }

    @Test
    fun `insert lines`() {
        assertEquals("a\nx\ny\nb\n", LineHunks.replaceLines("a\nb\n", 1, 1, "x\ny\n", 0, 2))
    }

    @Test
    fun `delete trailing lines without newline at end`() {
        assertEquals("a", LineHunks.replaceLines("a\nb", 1, 2, "", 0, 0))
    }

    @Test
    fun `replacement from source without trailing newline in the middle`() {
        assertEquals("a\nZ\nc\n", LineHunks.replaceLines("a\nb\nc\n", 1, 2, "Z", 0, 1))
    }

    @Test
    fun `append at end of file without newline`() {
        assertEquals("a\nb\n", LineHunks.replaceLines("a", 1, 1, "b\n", 0, 1))
    }
}
