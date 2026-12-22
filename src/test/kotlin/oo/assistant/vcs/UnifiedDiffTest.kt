package oo.assistant.vcs

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Diff für Commit-Message und Review: unterschiedliche Zeilenenden dürfen keinen Ganz-Datei-Diff erzeugen. */
class UnifiedDiffTest : BasePlatformTestCase() {

    fun testCrlfBeforeAndLfAfterShowsOnlyTheRealChange() {
        val lines = (1..20).map { "line $it" }
        val before = lines.joinToString("\r\n", postfix = "\r\n")
        val after = lines.map { if (it == "line 10") "line ten" else it }.joinToString("\n", postfix = "\n")

        val diff = UnifiedDiff.create("a.kt", before, after)

        val changed = diff.lines().filter { (it.startsWith("-") || it.startsWith("+")) && !it.startsWith("---") && !it.startsWith("+++") }
        assertEquals(listOf("-line 10", "+line ten"), changed)
        assertFalse("kein \\r im Diff", diff.contains('\r'))
    }

    fun testLimitAppliesInsideASingleHunk() {
        val file = (1..1_000).joinToString("\n") { "line $it" }
        val added = UnifiedDiff.create("a.kt", null, file, maxLines = 100)
        assertEquals(100, added.lines().drop(2).count { it.startsWith("+") || it.startsWith("-") })
        assertTrue(added, added.contains("+line 99\n… (901 hinzugefügte Zeilen ausgelassen)"))

        // Komplett umgeschriebene Datei: beide Seiten bleiben sichtbar
        val rewritten = UnifiedDiff.create("a.kt", file, file.replace("line", "row"), maxLines = 100)
        assertEquals(50, rewritten.lines().count { it.startsWith("-line") })
        assertEquals(50, rewritten.lines().count { it.startsWith("+row") })
        // Kurze Ergänzung nach langer Löschung geht nicht verloren
        val replaced = UnifiedDiff.create("a.kt", file, "row", maxLines = 100)
        assertEquals(99, replaced.lines().count { it.startsWith("-line") })
        assertEquals(1, replaced.lines().count { it.startsWith("+row") })
    }

    fun testLimitSkipsFurtherHunksAndLeavesSmallDiffsAlone() {
        val before = (1..100).joinToString("\n") { "line $it" }
        val after = (1..100).joinToString("\n") { if (it % 20 == 0) "row $it" else "line $it" }
        val limited = UnifiedDiff.create("a.kt", before, after, maxLines = 4)
        assertEquals(2, limited.lines().count { it.startsWith("@@") })
        assertTrue(limited, limited.endsWith("… (Diff gekürzt)\n"))
        val full = UnifiedDiff.create("a.kt", before, after, maxLines = 10)
        assertEquals(5, full.lines().count { it.startsWith("+row") })
        assertFalse(full, full.contains("…"))
    }

    fun testOnlyLineEndingsDifferGivesNoHunk() {
        val diff = UnifiedDiff.create("a.kt", "a\r\nb\r\n", "a\nb\n")
        assertFalse(diff, diff.contains("@@"))
    }
}
