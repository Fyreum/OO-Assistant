package oo.assistant.chat

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionLinesTest {

    private val markdown = """
        ## Pixelwerte in CSS

        Die Breite wird in **Pixeln** angegeben, damit
        das Layout stabil bleibt.

        - erster Punkt mit `code`
        - zweiter Punkt

        ```kotlin
        val width = 120
        val height = 80
        ```
    """.trimIndent()

    @Test
    fun locatesSingleLineIgnoringMarkup() {
        // Gerendert ohne Markdown-Zeichen
        assertEquals(1..1, SelectionLines.locate(markdown, "Pixelwerte in CSS"))
        assertEquals(6..6, SelectionLines.locate(markdown, "erster Punkt mit code"))
    }

    @Test
    fun softWrappedParagraphSpansSourceLines() {
        // Ein Absatz erscheint gerendert als eine Zeile, steht im Markdown aber auf zwei
        val selected = "Die Breite wird in Pixeln angegeben, damit das Layout stabil bleibt."
        assertEquals(3..4, SelectionLines.locate(markdown, selected))
    }

    @Test
    fun multiLineSelectionAcrossBlocks() {
        assertEquals(6..7, SelectionLines.locate(markdown, "erster Punkt mit code\nzweiter Punkt"))
        assertEquals(10..11, SelectionLines.locate(markdown, "val width = 120\nval height = 80"))
    }

    @Test
    fun partialLineSelection() {
        assertEquals(10..10, SelectionLines.locate(markdown, "width = 1"))
    }

    @Test
    fun hintPrefersLaterOccurrence() {
        val src = "foo()\nbar\nfoo()"
        assertEquals(1..1, SelectionLines.locate(src, "foo()"))
        assertEquals(3..3, SelectionLines.locate(src, "foo()", fromLine = 2))
        assertEquals(3, SelectionLines.lineOf(src, "foo()", fromLine = 2))
    }

    @Test
    fun unknownOrBlankSelection() {
        assertNull(SelectionLines.locate(markdown, "gibt es nicht"))
        assertNull(SelectionLines.locate(markdown, "   \n "))
    }

    @Test
    fun chatSnippetRefLabelsAndIdentity() {
        val a = AttachmentRef("", 16, 20, chat = ChatSnippet("Pixelwerte", "text"))
        val b = a.copy(chat = ChatSnippet("Pixelwerte", "anderer Text"))
        assertTrue(a.isChatSnippet)
        assertEquals("16-20", a.lineRange)
        assertFalse(a.sameTarget(b))
        assertTrue(a.sameTarget(a.copy(contentHash = 1)))
        assertEquals("Datei.kt:7", AttachmentRef("src/Datei.kt", 7, 7, selection = true).label)
    }

    @Test
    fun oldHistoryWithoutNewFieldsStillLoads() {
        val ref = Json { ignoreUnknownKeys = true }.decodeFromString(AttachmentRef.serializer(), """{"path":"a.kt","startLine":1,"endLine":2}""")
        assertFalse(ref.selection)
        assertNull(ref.chat)
    }

    @Test
    fun chatSnippetIsRenderedVerbatimWithOrigin() {
        val ref = AttachmentRef("", 16, 20, chat = ChatSnippet("Pixel\nwerte", "Zeile 1\nZeile 2\n"))
        val out = ContextComposer.renderChatSnippet(ref, ref.chat!!)
        assertEquals(
            "--- selected by the user in this chat (\"Pixel werte\" lines 16-20) ---\nZeile 1\nZeile 2\n--- end of chat selection ---\n",
            out,
        )
        val long = AttachmentRef("", chat = ChatSnippet("t", "x".repeat(25_000)))
        assertTrue(ContextComposer.renderChatSnippet(long, long.chat!!).contains(", truncated)"))
    }
}
