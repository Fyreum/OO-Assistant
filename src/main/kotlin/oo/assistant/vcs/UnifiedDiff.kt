package oo.assistant.vcs

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.progress.DumbProgressIndicator

/** Erzeugt einen kompakten Unified-Diff (für Commit-Messages und Tools). */
object UnifiedDiff {
    /** [maxLines] begrenzt die geänderten Zeilen (entfernt + hinzugefügt), auch innerhalb eines großen Hunks. */
    fun create(path: String, before: String?, after: String?, context: Int = 3, maxLines: Int = 400): String {
        val sb = StringBuilder()
        sb.append("--- ").append(if (before == null) "/dev/null" else "a/$path").append('\n')
        sb.append("+++ ").append(if (after == null) "/dev/null" else "b/$path").append('\n')
        // Zeilenenden angleichen: Git liefert die alte Fassung bei core.autocrlf=true mit CRLF, IntelliJ die aktuelle
        // normalisiert mit LF – sonst unterschiede sich jede Zeile um ein \r und der Diff zeigte die ganze Datei.
        val a = normalizeLineEndings(before.orEmpty())
        val b = normalizeLineEndings(after.orEmpty())
        val aLines = a.split('\n')
        val bLines = b.split('\n')
        val fragments = ComparisonManager.getInstance().compareLines(a, b, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE)
        var written = 0
        var i = 0
        while (i < fragments.size) {
            if (written >= maxLines) {
                sb.append("… (Diff gekürzt)\n")
                break
            }
            // benachbarte Fragmente zu einem Hunk zusammenfassen
            var j = i
            while (j + 1 < fragments.size && fragments[j + 1].startLine1 - fragments[j].endLine1 <= context * 2) j++
            val first = fragments[i]
            val last = fragments[j]
            val s1 = (first.startLine1 - context).coerceAtLeast(0)
            val e1 = (last.endLine1 + context).coerceAtMost(aLines.size)
            val s2 = (first.startLine2 - context).coerceAtLeast(0)
            val e2 = (last.endLine2 + context).coerceAtMost(bLines.size)
            sb.append("@@ -${s1 + 1},${e1 - s1} +${s2 + 1},${e2 - s2} @@\n")
            var pa = s1
            var k = i
            while (k <= j && written < maxLines) {
                val f = fragments[k]
                while (pa < f.startLine1) { sb.append(' ').append(aLines[pa]).append('\n'); pa++ }
                val removed = f.endLine1 - f.startLine1
                val added = f.endLine2 - f.startLine2
                // Reicht der Platz nicht für beide Seiten, bekommt keine mehr als die Hälfte auf Kosten der anderen
                val room = maxLines - written
                val shownAdded = minOf(added, maxOf(room - removed, room / 2))
                val shownRemoved = minOf(removed, room - shownAdded)
                appendLines(sb, '-', aLines, f.startLine1, removed, shownRemoved)
                appendLines(sb, '+', bLines, f.startLine2, added, shownAdded)
                written += shownRemoved + shownAdded
                pa = f.endLine1
                k++
            }
            // Hunk mittendrin beendet: Die Meldung folgt am Schleifenanfang
            if (k <= j) {
                i = k
                continue
            }
            while (pa < e1) { sb.append(' ').append(aLines[pa]).append('\n'); pa++ }
            i = j + 1
        }
        return sb.toString()
    }

    private fun appendLines(sb: StringBuilder, sign: Char, lines: List<String>, start: Int, count: Int, shown: Int) {
        for (l in start until start + shown) sb.append(sign).append(lines[l]).append('\n')
        if (shown < count) sb.append("… (").append(count - shown).append(if (sign == '-') " entfernte" else " hinzugefügte").append(" Zeilen ausgelassen)\n")
    }

    private fun normalizeLineEndings(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')
}
