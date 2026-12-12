package oo.assistant.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptLibraryTest {

    @Test
    fun `parses slash commands with and without arguments`() {
        assertEquals("tests" to "", PromptLibrary.parse("/tests"))
        assertEquals("tests" to "nur Randfälle", PromptLibrary.parse("  /Tests nur Randfälle "))
        assertEquals("fix" to "Zeile 1\nZeile 2", PromptLibrary.parse("/fix Zeile 1\nZeile 2"))
    }

    @Test
    fun `paths and plain text are not commands`() {
        assertNull(PromptLibrary.parse("/var/log/app.log ist voll"))
        assertNull(PromptLibrary.parse("Was macht /tests?"))
        assertNull(PromptLibrary.parse("/"))
    }

    @Test
    fun `arguments replace placeholder or are appended`() {
        val withPlaceholder = PromptCommand("x", "d", null, "Vorher \$ARGUMENTS nachher", PromptCommand.Source.USER)
        assertEquals("Vorher abc nachher", withPlaceholder.expand(" abc "))
        val without = PromptCommand("x", "d", null, "Mach das.", PromptCommand.Source.USER)
        assertEquals("Mach das.", without.expand(""))
        assertEquals("Mach das.\n\nZusätzliche Hinweise des Nutzers: schnell", without.expand("schnell"))
        // Eingebauter /fix ohne Zusatztext: kein hängender Platzhalter
        assertTrue(!PromptLibrary.FIX.expand("").contains("\$ARGUMENTS"))
    }

    @Test
    fun `prompt files use frontmatter for mode and description`() {
        val cmd = PromptLibrary.parse(
            "Review-PR.md",
            "---\ndescription: PR prüfen\nmode: plan\n---\nPrüfe \$ARGUMENTS gründlich.\n",
            PromptCommand.Source.PROJECT,
        )!!
        assertEquals("review-pr", cmd.name)
        assertEquals("PR prüfen", cmd.description)
        assertEquals(ChatMode.PLAN, cmd.mode)
        assertEquals("Prüfe #42 gründlich.", cmd.expand("#42"))
    }

    @Test
    fun `invalid prompt files are skipped`() {
        assertNull(PromptLibrary.parse("compact.md", "Text", PromptCommand.Source.USER))
        assertNull(PromptLibrary.parse("mit leerzeichen.md", "Text", PromptCommand.Source.USER))
        assertNull(PromptLibrary.parse("leer.md", "---\nmode: ask\n---\n\n", PromptCommand.Source.USER))
        val noFrontmatter = PromptLibrary.parse("kurz.md", "Erste Zeile\nZweite", PromptCommand.Source.USER)!!
        assertNull(noFrontmatter.mode)
        assertEquals("Erste Zeile", noFrontmatter.description)
    }

    @Test
    fun `context tokens become special attachments`() {
        val refs = ContextTokens.attachments("Prüfe #localChanges gegen #rule:legacy und #rule:Legacy, nicht foo#rule:x")
        assertEquals(
            listOf(SpecialContext(SpecialKind.LOCAL_CHANGES), SpecialContext(SpecialKind.RULE, "legacy")),
            refs.map { it.special },
        )
        assertTrue(ContextTokens.attachments("kein Verweis, nur ein #hashtag").isEmpty())
    }

    @Test
    fun `merge keeps the first attachment per target`() {
        val a = AttachmentRef("src/A.php", 1, 5, selection = true)
        val b = a.copy(contentHash = 7)
        val c = AttachmentRef("", special = SpecialContext(SpecialKind.LOCAL_CHANGES))
        assertEquals(listOf(a, c), ContextTokens.merge(listOf(a), listOf(b, c), listOf(c)))
    }

    @Test
    fun `enclosing symbol prefers innermost multi-line range`() {
        val ranges = listOf(1 to 400, 10 to 30, 12 to 12, 40 to 60)
        assertEquals(10 to 30, EditorTargets.pick(ranges, 12, maxLines = 600))
        assertEquals(1 to 400, EditorTargets.pick(ranges, 35, maxLines = 600))
        // Klasse zu groß: ohne passende Methode kein Anhang
        assertNull(EditorTargets.pick(ranges, 35, maxLines = 100))
        assertNull(EditorTargets.pick(ranges, 500, maxLines = 600))
    }

    @Test
    fun `snippet labels reflect their origin`() {
        val console = AttachmentRef("", chat = ChatSnippet("Run: tests", "Fatal error", SnippetOrigin.CONSOLE))
        assertEquals("Konsole: Run: tests", console.label)
        assertEquals("console output", console.summaryLabel)
        assertTrue(!console.isChatSnippet)
        val out = ContextComposer.renderChatSnippet(console, console.chat!!)
        assertTrue(out, out.startsWith("--- console output of \"Run: tests\" (selected by the user) ---\nFatal error\n"))
        val long = AttachmentRef("", chat = ChatSnippet("t", "X".repeat(10) + "b".repeat(25_000), SnippetOrigin.CONSOLE))
        val rendered = ContextComposer.renderChatSnippet(long, long.chat!!)
        assertTrue("Konsole behält das Ende", rendered.contains("truncated: last part only") && !rendered.contains("X"))
        val block = AttachmentRef("", chat = ChatSnippet("php", "<?php", SnippetOrigin.CODE_BLOCK))
        assertTrue(ContextComposer.renderChatSnippet(block, block.chat!!).startsWith("--- code block from an earlier answer, chosen by the user (language: php) ---"))
    }
}
