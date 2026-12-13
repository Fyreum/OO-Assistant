package oo.assistant.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review-Befunde `- [hoch] …` werden zu farbigen Labels, ohne Pfad-Links oder anderen Text zu verändern. */
class SeverityLabelsTest {

    @Test
    fun `marker at start of list item becomes label`() {
        val html = MarkdownHtml.body(
            """
            - [hoch] `src/A.kt:12` – Absturz. **Vorschlag:** prüfen
            - [Mittel] `src/B.kt:3` – Randfall
            - **[niedrig]** `src/C.kt:1` – Name
            - [vorbestehend] `src/D.kt:7` – alt
            """.trimIndent(),
        )
        assertTrue(html, html.contains("<span class=\"sev-hoch\">&nbsp;Hoch&nbsp;</span>"))
        assertTrue(html, html.contains("<span class=\"sev-mittel\">&nbsp;Mittel&nbsp;</span>"))
        assertTrue(html, html.contains("<span class=\"sev-niedrig\">&nbsp;Niedrig&nbsp;</span>"))
        assertTrue(html, html.contains("<span class=\"sev-vorbestehend\">&nbsp;Vorbestehend&nbsp;</span>"))
        assertFalse(html, html.contains("[hoch]"))
        assertTrue(html, html.contains("href=\"oo-file:src/A.kt:12\""))
    }

    @Test
    fun `marker at start of a heading becomes label`() {
        val html = MarkdownHtml.body("### [hoch] Preis aus dem Request übernommen\n\n- **Ort:** `src/Cart.php:12`")
        assertTrue(html, html.contains("<span class=\"sev-hoch\">&nbsp;Hoch&nbsp;</span>&nbsp;Preis aus dem Request"))
        assertFalse(html, html.contains("[hoch]"))
    }

    @Test
    fun `marker at start of a bold or plain paragraph becomes label`() {
        // Häufige Abweichung des Modells: Befund als fetter Absatz statt als Überschrift
        val boldTitle = MarkdownHtml.body("**[hoch] Kernschleife `AgentRunner` ist kaum getestet**\n\n- **Ort:** `a.kt:1`")
        assertTrue(boldTitle, boldTitle.contains("<p><span class=\"sev-hoch\">&nbsp;Hoch&nbsp;</span>&nbsp;<strong>Kernschleife <code>AgentRunner</code> ist kaum getestet</strong></p>"))
        val boldMarker = MarkdownHtml.body("**[mittel]** Randfall")
        assertTrue(boldMarker, boldMarker.contains("<p><span class=\"sev-mittel\">&nbsp;Mittel&nbsp;</span>&nbsp;Randfall</p>"))
        val plain = MarkdownHtml.body("[niedrig] – Name")
        assertTrue(plain, plain.contains("<p><span class=\"sev-niedrig\">&nbsp;Niedrig&nbsp;</span>&nbsp;Name</p>"))
        listOf(boldTitle, boldMarker, plain).forEach { assertFalse(it, it.contains("[")) }
    }

    @Test
    fun `report format asks for headings with literal markers`() {
        val system = oo.assistant.agent.Prompts.SYSTEM
        assertTrue(system.contains("\"### [hoch] <title>\""))
        assertTrue(system.contains("no category or group headings"))
    }

    @Test
    fun `loose list items are labelled too`() {
        val html = MarkdownHtml.body("- [hoch] `a.kt:1` – x\n\n- [niedrig] `b.kt:2` – y")
        assertTrue(html, html.contains("sev-hoch"))
        assertTrue(html, html.contains("sev-niedrig"))
    }

    @Test
    fun `marker elsewhere and unknown levels stay text`() {
        val html = MarkdownHtml.body("Der Wert [hoch] steht im Satz.\n\n- [kritisch] etwas\n- Text mit [hoch] in der Mitte")
        assertFalse(html, html.contains("sev-"))
        assertTrue(html, html.contains("[hoch]"))
        assertTrue(html, html.contains("[kritisch]"))
    }
}
