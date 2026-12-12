package oo.assistant.chat

/**
 * Ordnet im Chat markierten Text den Zeilen des Nachrichten-Quelltexts (Markdown) zu.
 *
 * Die Markierung stammt aus der gerenderten Ansicht: Markdown-Zeichen fehlen, Absätze mit weichen Umbrüchen
 * erscheinen als eine Zeile. Verglichen wird daher normalisiert (ohne Markdown-Zeichen, Leerraum zusammengefasst)
 * und nur über den Anfang der ersten bzw. das Ende der letzten markierten Zeile.
 */
object SelectionLines {

    private const val ANCHOR = 32
    private val MARKUP = Regex("[*_`#>|~\\[\\]()]")
    private val LIST_MARKER = Regex("^\\s*(?:[-+*]|\\d+[.)])\\s+")
    private val SPACE = Regex("\\s+")

    /**
     * Liefert den 1-basierten Zeilenbereich von [selected] in [source] oder `null`, wenn nichts passt.
     * [fromLine] (1-basiert) bevorzugt Treffer ab dieser Zeile, z. B. den Beginn des markierten Abschnitts.
     */
    fun locate(source: String, selected: String, fromLine: Int = 1): IntRange? {
        val src = source.lines().map(::normalize)
        val sel = selected.lines().map(::normalize).filter { it.isNotEmpty() }
        if (sel.isEmpty() || src.isEmpty()) return null
        val head = sel.first().take(ANCHOR)
        val all = sel.joinToString(" ")
        val tail = all.takeLast(ANCHOR)
        // Der Quelltext der Markierung ist kaum länger als sie selbst (nur Markdown-Zeichen) – danach abbrechen
        val maxJoined = all.length * 2 + 200
        val hint = (fromLine - 1).coerceIn(0, src.lastIndex)
        val start = (hint..src.lastIndex).firstOrNull { startsIn(src, it, head) }
            ?: (0 until hint).firstOrNull { startsIn(src, it, head) }
            ?: return null
        // Ende: erste Zeile, bis zu der der zusammengefügte Quelltext das Ende der Markierung enthält
        val joined = StringBuilder()
        var end: Int? = null
        for (j in start..src.lastIndex) {
            if (src[j].isEmpty()) continue
            if (joined.isNotEmpty()) joined.append(' ')
            joined.append(src[j])
            if (joined.contains(tail)) {
                end = j
                break
            }
            if (joined.length > maxJoined) break
        }
        val last = end ?: (start + sel.size - 1).coerceAtMost(src.lastIndex)
        return (start + 1)..(last + 1)
    }

    /** [head] beginnt in Zeile [i] – auch wenn es dort umbricht und in der nächsten Zeile weitergeht. */
    private fun startsIn(src: List<String>, i: Int, head: String): Boolean {
        val line = src[i]
        if (line.isEmpty()) return false
        if (line.contains(head)) return true
        val next = src.getOrNull(i + 1)?.takeIf { it.isNotEmpty() } ?: return false
        val index = "$line $next".indexOf(head)
        return index in 0 until line.length
    }

    /** Erste Zeile (1-basiert), ab der [segment] in [source] beginnt, z. B. für Abschnitte einer Nachricht. */
    fun lineOf(source: String, segment: String, fromLine: Int = 1): Int? {
        val first = segment.lines().firstOrNull { it.isNotBlank() } ?: return null
        val lines = source.lines()
        val from = (fromLine - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val index = (from until lines.size).firstOrNull { lines[it].contains(first) } ?: return null
        return index + 1
    }

    internal fun normalize(line: String): String =
        LIST_MARKER.replace(line, "").replace(MARKUP, "").replace(SPACE, " ").trim()
}
