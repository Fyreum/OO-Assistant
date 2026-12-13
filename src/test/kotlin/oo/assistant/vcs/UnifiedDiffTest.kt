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

    fun testOnlyLineEndingsDifferGivesNoHunk() {
        val diff = UnifiedDiff.create("a.kt", "a\r\nb\r\n", "a\nb\n")
        assertFalse(diff, diff.contains("@@"))
    }
}
