package oo.assistant.tools.write

import oo.assistant.sandbox.ToolInputException

/**
 * Exaktes Search/Replace für LLM-Edits. Robuste Fehlermeldungen (mit Trefferzeilen), damit das Modell
 * sich selbst korrigieren kann. Fallback: Übereinstimmung ganzer Zeilen bei abweichender Einrückung.
 */
object TextEdits {
    data class Edit(val oldText: String, val newText: String, val replaceAll: Boolean = false)

    data class Outcome(val text: String, val firstChangedOffset: Int, val lastChangedOffset: Int, val replacements: Int, val notes: List<String>)

    fun apply(original: String, edits: List<Edit>): Outcome {
        if (edits.isEmpty()) throw ToolInputException("Keine Änderungen angegeben.")
        var text = original
        var first = Int.MAX_VALUE
        var last = -1
        var count = 0
        val notes = mutableListOf<String>()
        for ((i, raw) in edits.withIndex()) {
            val edit = Edit(raw.oldText.replace("\r\n", "\n"), raw.newText.replace("\r\n", "\n"), raw.replaceAll)
            if (edit.oldText.isEmpty()) throw ToolInputException("Edit ${i + 1}: old_text ist leer. Für neue Inhalte insert_code oder write_file nutzen.")
            if (edit.oldText == edit.newText) throw ToolInputException("Edit ${i + 1}: old_text und new_text sind identisch.")
            val positions = occurrences(text, edit.oldText)
            when {
                positions.size == 1 || (positions.size > 1 && edit.replaceAll) -> {
                    var shift = 0
                    for (pos in positions) {
                        val p = pos + shift
                        text = text.substring(0, p) + edit.newText + text.substring(p + edit.oldText.length)
                        first = minOf(first, p)
                        last = maxOf(last, p + edit.newText.length)
                        shift += edit.newText.length - edit.oldText.length
                        count++
                    }
                }
                positions.size > 1 -> {
                    val lines = positions.take(10).map { lineOf(text, it) }
                    throw ToolInputException(
                        "Edit ${i + 1}: old_text kommt ${positions.size}x vor (Zeilen ${lines.joinToString()}). " +
                            "Mehr umgebenden Kontext angeben oder replace_all=true setzen.",
                    )
                }
                else -> {
                    val fuzzy = fuzzyLineMatch(text, edit.oldText)
                    if (fuzzy == null) {
                        throw ToolInputException(
                            "Edit ${i + 1}: old_text nicht gefunden. Datei vorher mit read_file/read_symbol lesen und den Text exakt " +
                                "(inkl. Einrückung) übernehmen." + hint(text, edit.oldText),
                        )
                    }
                    val (start, end) = fuzzy
                    var replacement = edit.newText
                    if (text.substring(start, end).endsWith("\n") && !replacement.endsWith("\n")) replacement += "\n"
                    text = text.substring(0, start) + replacement + text.substring(end)
                    first = minOf(first, start)
                    last = maxOf(last, start + replacement.length)
                    count++
                    notes += "Edit ${i + 1}: Treffer nur bei ignorierter Einrückung (Zeile ${lineOf(text, start)}) – Einrückung prüfen."
                }
            }
        }
        return Outcome(text, first.coerceAtMost(text.length), last.coerceAtLeast(0), count, notes)
    }

    fun occurrences(text: String, needle: String): List<Int> {
        val result = mutableListOf<Int>()
        var idx = text.indexOf(needle)
        while (idx >= 0) {
            result += idx
            idx = text.indexOf(needle, idx + needle.length.coerceAtLeast(1))
        }
        return result
    }

    fun lineOf(text: String, offset: Int): Int {
        var line = 1
        for (i in 0 until offset.coerceAtMost(text.length)) if (text[i] == '\n') line++
        return line
    }

    /** Findet einen eindeutigen Block ganzer Zeilen, der sich nur in Leerraum am Zeilenrand unterscheidet. */
    private fun fuzzyLineMatch(text: String, old: String): Pair<Int, Int>? {
        val needle = old.trimEnd('\n').split('\n').map { it.trim() }
        if (needle.all { it.isEmpty() }) return null
        val lines = text.split('\n')
        val starts = IntArray(lines.size)
        var off = 0
        for (i in lines.indices) {
            starts[i] = off; off += lines[i].length + 1
        }
        val matches = mutableListOf<Int>()
        for (i in 0..lines.size - needle.size) {
            var ok = true
            for (j in needle.indices) if (lines[i + j].trim() != needle[j]) {
                ok = false; break
            }
            if (ok) matches += i
            if (matches.size > 1) return null
        }
        val i = matches.singleOrNull() ?: return null
        val start = starts[i]
        val lastLine = i + needle.size - 1
        val end = (starts[lastLine] + lines[lastLine].length + 1).coerceAtMost(text.length)
        return start to end
    }

    private fun hint(text: String, old: String): String {
        val firstLine = old.lineSequence().map { it.trim() }.firstOrNull { it.length >= 4 } ?: return ""
        val hits = text.lineSequence().withIndex().filter { it.value.contains(firstLine) }.take(3).map { it.index + 1 }.toList()
        return if (hits.isEmpty()) "" else " Die erste Zeile kommt in Zeile(n) ${hits.joinToString()} vor."
    }
}
