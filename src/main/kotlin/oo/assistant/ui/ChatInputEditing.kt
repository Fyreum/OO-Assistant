package oo.assistant.ui

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.SwingUndoUtil
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.event.UndoableEditListener
import javax.swing.undo.CompoundEdit

/**
 * Editor-Komfort für das Chat-Eingabefeld, angelehnt an den IDE-Editor:
 * - Shift+Enter fügt einen Zeilenumbruch ein (Enter sendet).
 * - Klammer oder Anführungszeichen bei markiertem Text umschließt die Markierung, statt sie zu ersetzen
 *   (wie die IDE-Einstellung „Surround selection on typing quote or brace“, die auch hier gilt).
 * - Rückgängig/Wiederholen.
 * - Zeile bzw. Markierung duplizieren und Zeile löschen mit den Tastenkürzeln der aktiven Keymap.
 */
internal object ChatInputEditing {

    /** Öffnende Zeichen und ihr Gegenstück (wie die Klammer-/Quote-Paare des Editors, dazu Backticks für Code). */
    private val PAIRS = mapOf('(' to ')', '[' to ']', '{' to '}', '"' to '"', '\'' to '\'', '`' to '`')

    fun install(area: JTextArea) {
        SwingUndoUtil.addUndoRedoActions(area)
        area.addKeyListener(object : KeyAdapter() {
            override fun keyTyped(e: KeyEvent) {
                if (surround(area, e.keyChar)) e.consume()
            }
        })
        // Lokal registriert: hat Vorrang vor gleichnamigen Kürzeln der IDE (z. B. „Start New Line“ auf Shift+Enter)
        register(area, CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK))) { insertNewline(area) }
        register(area, KeymapUtil.getActiveKeymapShortcuts(IdeActions.ACTION_EDITOR_DUPLICATE)) { duplicate(area) }
        register(area, KeymapUtil.getActiveKeymapShortcuts(IdeActions.ACTION_EDITOR_DELETE_LINE)) { deleteLines(area) }
    }

    private fun register(area: JTextArea, shortcuts: ShortcutSet, run: () -> Unit) {
        if (shortcuts.shortcuts.isEmpty()) return
        DumbAwareAction.create { if (area.isEditable && area.isEnabled) run() }.registerCustomShortcutSet(shortcuts, area)
    }

    /** Zeilenumbruch an der Cursorposition (ersetzt eine Markierung). */
    fun insertNewline(area: JTextArea) {
        oneUndoStep(area) { area.replaceSelection("\n") }
    }

    /** Umschließt die Markierung mit [open] und dem Gegenstück; die Markierung bleibt auf dem Text. */
    internal fun surround(area: JTextArea, open: Char): Boolean {
        val close = PAIRS[open] ?: return false
        val start = area.selectionStart
        val end = area.selectionEnd
        if (end <= start || !area.isEditable || !area.isEnabled) return false
        if (!surroundEnabled()) return false
        oneUndoStep(area) {
            area.document.insertString(end, close.toString(), null)
            area.document.insertString(start, open.toString(), null)
        }
        area.select(start + 1, end + 1)
        return true
    }

    private fun surroundEnabled(): Boolean =
        runCatching { CodeInsightSettings.getInstance().SURROUND_SELECTION_ON_QUOTE_TYPED }.getOrDefault(true)

    /** Markierung hinter sich kopieren (Kopie markiert) bzw. ohne Markierung die Zeile darunter (Cursor in der Kopie). */
    internal fun duplicate(area: JTextArea) {
        val doc = area.document
        val start = area.selectionStart
        val end = area.selectionEnd
        if (end > start) {
            val text = doc.getText(start, end - start)
            oneUndoStep(area) { doc.insertString(end, text, null) }
            area.select(end, end + text.length)
            return
        }
        val line = area.getLineOfOffset(start)
        val lineStart = area.getLineStartOffset(line)
        val lineEnd = area.getLineEndOffset(line)
        val text = doc.getText(lineStart, lineEnd - lineStart)
        val column = start - lineStart
        if (text.endsWith("\n")) {
            oneUndoStep(area) { doc.insertString(lineEnd, text, null) }
            area.caretPosition = lineEnd + column
        } else {
            oneUndoStep(area) { doc.insertString(lineEnd, "\n" + text, null) }
            area.caretPosition = lineEnd + 1 + column
        }
    }

    /** Löscht die Zeilen der Markierung bzw. die Zeile des Cursors. */
    internal fun deleteLines(area: JTextArea) {
        val doc = area.document
        if (doc.length == 0) return
        val start = area.selectionStart
        val end = area.selectionEnd
        val first = area.getLineOfOffset(start)
        var last = area.getLineOfOffset(end)
        // Endet die Markierung am Zeilenanfang, zählt diese Zeile nicht mit
        if (end > start && last > first && area.getLineStartOffset(last) == end) last--
        var from = area.getLineStartOffset(first)
        val to = area.getLineEndOffset(last)
        // Letzte Zeile ohne Umbruch: den Umbruch davor mitlöschen, damit keine leere Zeile übrig bleibt
        if (to == doc.length && from > 0 && (to == from || doc.getText(to - 1, 1) != "\n")) from--
        oneUndoStep(area) { doc.remove(from, to - from) }
        val pos = from.coerceIn(0, doc.length)
        area.caretPosition = area.getLineStartOffset(area.getLineOfOffset(pos))
    }

    /** Fasst die Änderungen in [block] zu einem Rückgängig-Schritt zusammen. */
    private inline fun oneUndoStep(area: JTextArea, block: () -> Unit) {
        val doc = area.document
        val undo = SwingUndoUtil.getUndoManager(area)
        if (undo == null) {
            block()
            return
        }
        val compound = CompoundEdit()
        val collector = UndoableEditListener { compound.addEdit(it.edit) }
        doc.removeUndoableEditListener(undo)
        doc.addUndoableEditListener(collector)
        try {
            block()
        } finally {
            doc.removeUndoableEditListener(collector)
            doc.addUndoableEditListener(undo)
            compound.end()
            if (compound.isSignificant) undo.addEdit(compound)
        }
    }
}
