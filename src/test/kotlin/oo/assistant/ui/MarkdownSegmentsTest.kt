package oo.assistant.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSegmentsTest {
    @Test
    fun `splits text and closed code blocks`() {
        val segments = MarkdownSegments.split("Intro\n\n```php\n<?php echo 1;\n```\nOutro")
        assertEquals(3, segments.size)
        val code = segments[1] as MarkdownSegments.Code
        assertEquals("php", code.language)
        assertEquals("<?php echo 1;", code.code)
        assertTrue(code.closed)
        assertEquals("Outro", (segments[2] as MarkdownSegments.Text).markdown)
    }

    @Test
    fun `unterminated fence while streaming`() {
        val segments = MarkdownSegments.split("Text\n```kotlin\nval a = 1\nval b")
        val code = segments.last() as MarkdownSegments.Code
        assertFalse(code.closed)
        assertEquals("val a = 1\nval b", code.code)
    }

    @Test
    fun `file references become links`() {
        val html = MarkdownHtml.toHtml("Siehe `src/Service/Invoice.php:42` und `1.5`")
        assertTrue(html.contains("href=\"oo-file:src/Service/Invoice.php:42\""))
        assertFalse(html.contains("oo-file:1.5"))
    }
}
