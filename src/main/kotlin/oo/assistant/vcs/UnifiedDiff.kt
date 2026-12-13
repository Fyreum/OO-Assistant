package oo.assistant.vcs

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.progress.DumbProgressIndicator

/** Erzeugt einen kompakten Unified-Diff (für Commit-Messages und Tools). */
object UnifiedDiff {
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
            var pb = s2
            for (k in i..j) {
                val f = fragments[k]
                while (pa < f.startLine1) { sb.append(' ').append(aLines[pa]).append('\n'); pa++; pb++ }
                for (l in f.startLine1 until f.endLine1) sb.append('-').append(aLines[l]).append('\n')
                for (l in f.startLine2 until f.endLine2) sb.append('+').append(bLines[l]).append('\n')
                written += (f.endLine1 - f.startLine1) + (f.endLine2 - f.startLine2)
                pa = f.endLine1; pb = f.endLine2
            }
            while (pa < e1) { sb.append(' ').append(aLines[pa]).append('\n'); pa++ }
            if (written > maxLines) {
                sb.append("… (Diff gekürzt)\n")
                break
            }
            i = j + 1
        }
        return sb.toString()
    }

    private fun normalizeLineEndings(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')
}
