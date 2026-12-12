package oo.assistant.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeBlockHintsTest {

    private fun code(markdown: String) = MarkdownSegments.split(markdown).filterIsInstance<MarkdownSegments.Code>().single()

    @Test
    fun `path in info string`() {
        assertEquals("src/Foo.php", code("```php src/Foo.php\n<?php\n```").pathHint)
        assertEquals("src/Foo.php", code("```php title=\"src/Foo.php\"\n<?php\n```").pathHint)
        assertEquals("src/Foo.php", code("```php:src/Foo.php\n<?php\n```").pathHint)
        assertNull(code("```php\n<?php\n```").pathHint)
    }

    @Test
    fun `info string that is a path sets the language from the extension`() {
        val block = code("```src/Service/Invoice.php\n<?php\n```")
        assertEquals("src/Service/Invoice.php", block.pathHint)
        assertEquals("php", block.language)
        assertEquals("php", code("```php src/Foo.php\n<?php\n```").language)
    }

    @Test
    fun `path from the text right before the block`() {
        assertEquals("src/Foo.php", CodeBlockHints.fromText("Ändere in `src/Foo.php:12` die Methode:"))
        assertEquals("b.php", CodeBlockHints.fromText("Erst `a.php`, dann `b.php`:"))
        // Nur die letzten beiden Zeilen zählen
        assertNull(CodeBlockHints.fromText("`alt.php`\n\nZeile 1\nZeile 2\nZeile 3"))
        assertNull(CodeBlockHints.fromText("Version `1.5` und `../geheim.php`"))
        assertNull(CodeBlockHints.fromText(null))
    }
}
