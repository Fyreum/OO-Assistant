package oo.assistant.changes

/**
 * Reine Zeilen-Operationen für Hunk-weises Annehmen/Verwerfen (zeilenendenerhaltend).
 * Zeilenindizes sind 0-basiert, Bereiche halboffen [start, end) – wie bei LineFragment der Diff-API.
 */
object LineHunks {
    data class Hunk(val start1: Int, val end1: Int, val start2: Int, val end2: Int)

    /** Zerlegt Text in Zeilen inkl. Zeilenumbruch; die letzte Zeile kann ohne Umbruch sein. */
    fun split(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var start = 0
        for (i in text.indices) {
            if (text[i] == '\n') {
                result += text.substring(start, i + 1)
                start = i + 1
            }
        }
        if (start < text.length) result += text.substring(start)
        return result
    }

    fun lineCount(text: String): Int = split(text).size

    /** Ersetzt in [target] die Zeilen [tStart, tEnd) durch die Zeilen [sStart, sEnd) aus [source]. */
    fun replaceLines(target: String, tStart: Int, tEnd: Int, source: String, sStart: Int, sEnd: Int): String {
        val t = split(target)
        val s = split(source)
        val before = t.subList(0, tStart.coerceIn(0, t.size)).toMutableList()
        val removed = t.subList(tStart.coerceIn(0, t.size), tEnd.coerceIn(tStart.coerceIn(0, t.size), t.size))
        val after = t.subList(tEnd.coerceIn(0, t.size), t.size)
        val replacement = s.subList(sStart.coerceIn(0, s.size), sEnd.coerceIn(sStart.coerceIn(0, s.size), s.size)).toMutableList()

        if (replacement.isNotEmpty() && after.isNotEmpty() && !replacement.last().endsWith("\n")) {
            replacement[replacement.lastIndex] = replacement.last() + "\n"
        }
        if (before.isNotEmpty() && !before.last().endsWith("\n") && (replacement.isNotEmpty() || after.isNotEmpty())) {
            before[before.lastIndex] = before.last() + "\n"
        }
        if (after.isEmpty() && replacement.isEmpty() && before.isNotEmpty() && removed.isNotEmpty() && !removed.last().endsWith("\n")) {
            // Entfernte Endzeilen hatten keinen abschließenden Umbruch → Zustand übernehmen
            before[before.lastIndex] = before.last().removeSuffix("\n")
        }
        return (before + replacement + after).joinToString("")
    }
}
