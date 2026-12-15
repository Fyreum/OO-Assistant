package oo.assistant.ui

import com.intellij.util.ui.SwingUndoUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JTextArea

class ChatInputEditingTest {

    private fun area(text: String) = JTextArea(text).also { SwingUndoUtil.addUndoRedoActions(it) }

    @Test
    fun `typing a brace or quote surrounds the selection and keeps it selected`() {
        val area = area("siehe foo bar")
        area.select(6, 9)
        assertTrue(ChatInputEditing.surround(area, '('))
        assertEquals("siehe (foo) bar", area.text)
        assertEquals("foo", area.selectedText)
        assertTrue(ChatInputEditing.surround(area, '`'))
        assertEquals("siehe (`foo`) bar", area.text)
        // Ein Rückgängig-Schritt je Umklammerung
        SwingUndoUtil.getUndoManager(area)!!.undo()
        assertEquals("siehe (foo) bar", area.text)
    }

    @Test
    fun `without selection or for other characters nothing is surrounded`() {
        val area = area("abc")
        area.caretPosition = 1
        assertFalse(ChatInputEditing.surround(area, '('))
        area.select(0, 3)
        assertFalse(ChatInputEditing.surround(area, 'x'))
        assertEquals("abc", area.text)
    }

    @Test
    fun `newline replaces the selection`() {
        val area = area("ab cd")
        area.select(2, 3)
        ChatInputEditing.insertNewline(area)
        assertEquals("ab\ncd", area.text)
        assertEquals(3, area.caretPosition)
    }

    @Test
    fun `duplicate copies the line or the selection`() {
        val area = area("eins\nzwei")
        area.caretPosition = 7 // "zw|ei"
        ChatInputEditing.duplicate(area)
        assertEquals("eins\nzwei\nzwei", area.text)
        assertEquals(12, area.caretPosition)
        area.caretPosition = 1
        ChatInputEditing.duplicate(area)
        assertEquals("eins\neins\nzwei\nzwei", area.text)
        area.select(0, 2)
        ChatInputEditing.duplicate(area)
        assertEquals("eiei" + "ns\neins\nzwei\nzwei", area.text)
        assertEquals("ei", area.selectedText)
    }

    @Test
    fun `delete line removes the lines without leaving an empty one`() {
        val area = area("eins\nzwei\ndrei")
        area.caretPosition = 6
        ChatInputEditing.deleteLines(area)
        assertEquals("eins\ndrei", area.text)
        area.caretPosition = area.text.length
        ChatInputEditing.deleteLines(area)
        assertEquals("eins", area.text)
        ChatInputEditing.deleteLines(area)
        assertEquals("", area.text)
    }
}
