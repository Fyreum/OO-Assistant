package oo.assistant.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Modellantworten dürfen beim Anzeigen nichts nachladen oder ausführen (Datenabfluss per Bild-URL u. ä.). */
class MarkdownSafetyTest {

    private val dangerousTags = Regex("<\\s*(img|object|applet|embed|iframe|frame|form|input|button|select|textarea|link|meta|base|style|script)\\b", RegexOption.IGNORE_CASE)

    private fun assertNoActiveContent(html: String) {
        assertFalse("aktiver Inhalt in: $html", dangerousTags.containsMatchIn(html))
        assertFalse("style-Attribut in: $html", Regex("<[^>]*\\sstyle\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse("src-Attribut in: $html", Regex("<[^>]*\\ssrc\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
        for (href in Regex("href=\"([^\"]*)\"").findAll(html).map { it.groupValues[1] }) {
            assertTrue("unsicherer Link $href in: $html", HtmlSanitizer.isSafeHref(href))
        }
    }

    @Test
    fun `markdown image becomes a plain link`() {
        val html = MarkdownHtml.body("Sieh hier: ![x](https://evil/?d=1)")
        assertNoActiveContent(html)
        assertFalse(html.contains("<img"))
        assertTrue(html, html.contains("Bild: x"))
        assertTrue(html, html.contains("href=\"https://evil/?d=1\""))
    }

    @Test
    fun `reference image and image inside link`() {
        val html = MarkdownHtml.body("![alt][ref] und [![logo](https://e/i.png)](https://example.org)\n\n[ref]: https://evil/a.png")
        assertNoActiveContent(html)
        assertTrue(html, html.contains("Bild: alt"))
        assertTrue(html, html.contains("Bild: logo"))
        assertFalse("keine verschachtelten Links: $html", html.contains("<a href=\"https://e/i.png\""))
    }

    @Test
    fun `raw html img is escaped`() {
        val html = MarkdownHtml.body("Text <img src=https://evil/?q=secret> mehr <img src=\"https://evil/x.png\" alt=\"\">")
        assertNoActiveContent(html)
        // Als Text sichtbar (die URL darin wird von GFM evtl. zu einem normalen, klickbaren Link)
        assertTrue(html, html.contains("&lt;img src="))
    }

    @Test
    fun `smb image path is not loaded`() {
        val html = MarkdownHtml.body("![a](file://host/share/a.png) <img src=\"file://host/share/b.png\">")
        assertNoActiveContent(html)
        assertFalse(html, html.contains("href=\"file:"))
    }

    @Test
    fun `object and applet are escaped`() {
        val html = MarkdownHtml.body("<object classid=\"clsid:javax.swing.JButton\"><param name=x value=y></object>\n\n<applet code=X></applet>")
        assertNoActiveContent(html)
        assertTrue(html, html.contains("&lt;object"))
    }

    @Test
    fun `html blocks and forms are escaped`() {
        val html = MarkdownHtml.body("<form action=\"https://evil\"><input name=a></form>\n\n<div style=\"background:url(https://evil)\">x</div>\n\n> <iframe src=https://evil>\n> </iframe>")
        assertNoActiveContent(html)
        assertTrue(html, html.contains("&lt;form"))
        assertTrue(html, html.contains("&lt;div style="))
    }

    @Test
    fun `style link meta and base are removed`() {
        val html = MarkdownHtml.body("<style>@import url(https://evil/x.css);</style>\n\n<link rel=stylesheet href=https://evil/y.css>\n\nText <meta http-equiv=refresh> <base href=https://evil/>")
        assertNoActiveContent(html)
    }

    @Test
    fun `javascript and other schemes are not links`() {
        val html = MarkdownHtml.body("[a](javascript:alert(1)) [b](vbscript:x) [c](mailto:a@b.de) [d](file://host/share) <a href=\"javascript:alert(1)\">e</a>")
        assertNoActiveContent(html)
        assertFalse(html, Regex("<a[^>]*href=\"[^\"]*(javascript|vbscript|mailto|file):", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(html, html.contains("href=\"#\""))
    }

    @Test
    fun `sanitizer strips dangerous tags and attributes`() {
        val html = HtmlSanitizer.sanitize(
            "<p style=\"background-image:url(https://evil)\" onclick=\"x()\">t</p><img src=\"https://evil\"><table background=\"https://evil/b.png\">" +
                "<a href=\"jav&#x61;script:alert(1)\">a</a><a href=\" //host/share\">b</a><a href=\"https://ok.de/?a=1&amp;b=2\">c</a>" +
                "<object classid=\"clsid:x\"></object><embed src=x><iframe src=x></iframe><frameset><frame src=x></frameset>",
        )
        assertNoActiveContent(html)
        assertFalse(html, html.contains("background"))
        assertFalse(html, html.contains("onclick"))
        assertFalse(html, html.contains("javascript", ignoreCase = true))
        assertFalse(html, html.contains("//host"))
        assertTrue(html, html.contains("<a href=\"https://ok.de/?a=1&amp;b=2\">c</a>"))
        assertTrue(html, html.contains("<p>t</p>"))
    }

    @Test
    fun `safe href rules`() {
        assertTrue(HtmlSanitizer.isSafeHref("https://example.org/x"))
        assertTrue(HtmlSanitizer.isSafeHref("http://example.org"))
        assertTrue(HtmlSanitizer.isSafeHref("oo-file:src/A.php:12"))
        assertTrue(HtmlSanitizer.isSafeHref("src/Service/Invoice.php"))
        assertTrue(HtmlSanitizer.isSafeHref("Invoice.php:12"))
        assertTrue(HtmlSanitizer.isSafeHref("README.md#L3"))
        assertFalse(HtmlSanitizer.isSafeHref("javascript:alert(1)"))
        assertFalse(HtmlSanitizer.isSafeHref("JavaScript:alert(1)"))
        assertFalse(HtmlSanitizer.isSafeHref("java\tscript:alert(1)"))
        assertFalse(HtmlSanitizer.isSafeHref("javascript:1"))
        assertFalse(HtmlSanitizer.isSafeHref("file://host/share"))
        assertFalse(HtmlSanitizer.isSafeHref("mailto:a@b.de"))
        assertFalse(HtmlSanitizer.isSafeHref("data:text/html,x"))
        assertFalse(HtmlSanitizer.isSafeHref("//host/share"))
        assertFalse(HtmlSanitizer.isSafeHref("\\\\host\\share"))
        assertFalse(HtmlSanitizer.isSafeHref("#"))
        assertFalse(HtmlSanitizer.isSafeHref(""))
    }

    @Test
    fun `regular markdown stays intact`() {
        val html = MarkdownHtml.body(
            """
            # Titel

            Text mit **fett**, `inline` und [Link](https://example.org/a?b=1) sowie [Datei](src/A.php) und `src/Service/Invoice.php:42`.

            | A | B |
            |---|---|
            | 1<br>2 | `x` |

            - [x] Erledigt
            - [ ] Offen

            ---

            > Zitat
            """.trimIndent(),
        )
        assertNoActiveContent(html)
        assertTrue(html, html.contains("<h1>Titel</h1>"))
        assertTrue(html, html.contains("<strong>fett</strong>"))
        assertTrue(html, html.contains("<code>inline</code>"))
        assertTrue(html, html.contains("href=\"https://example.org/a?b=1\""))
        assertTrue(html, html.contains("href=\"src/A.php\""))
        assertTrue(html, html.contains("href=\"oo-file:src/Service/Invoice.php:42\""))
        assertTrue(html, html.contains("<table cellspacing=\"0\">"))
        assertTrue(html, html.contains("1<br>2"))
        assertTrue(html, html.contains("☑"))
        assertTrue(html, html.contains("☐"))
        assertTrue(html, html.contains("<div class=\"hr\">"))
        assertTrue(html, html.contains("<blockquote>"))
    }

    @Test
    fun `simple inline formatting tags are kept`() {
        val html = MarkdownHtml.body("a <b>fett</b> <kbd>Ctrl</kbd> <span title=x>y</span>")
        assertTrue(html, html.contains("<b>fett</b>"))
        assertTrue(html, html.contains("<kbd>Ctrl</kbd>"))
        assertTrue(html, html.contains("&lt;span title=x&gt;"))
    }
}
