package oo.assistant.ui

import com.intellij.openapi.util.text.StringUtil
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

/** Zerlegt Markdown in Text- und Code-Segmente (Code wird mit echten IDE-Editoren dargestellt). */
object MarkdownSegments {
    sealed interface Segment
    data class Text(val markdown: String) : Segment
    data class Code(val language: String, val code: String, val closed: Boolean) : Segment

    private val fence = Regex("^ {0,3}(```+|~~~+)\\s*([\\w#+.-]*)[^\\n]*$")

    fun split(markdown: String): List<Segment> {
        val result = mutableListOf<Segment>()
        val text = StringBuilder()
        val lines = markdown.split('\n')
        var i = 0
        while (i < lines.size) {
            val match = fence.matchEntire(lines[i])
            if (match == null) {
                text.append(lines[i]).append('\n')
                i++
                continue
            }
            val marker = match.groupValues[1]
            val lang = match.groupValues[2]
            if (text.isNotBlank()) result += Text(text.toString().trimEnd('\n'))
            text.clear()
            val code = StringBuilder()
            var j = i + 1
            var closed = false
            while (j < lines.size) {
                val l = lines[j]
                if (l.trimStart().startsWith(marker.substring(0, 3)) && l.trim().all { it == marker[0] } && l.trim().length >= marker.length) {
                    closed = true
                    break
                }
                code.append(l).append('\n')
                j++
            }
            result += Code(lang, code.toString().removeSuffix("\n"), closed)
            i = if (closed) j + 1 else j
        }
        if (text.isNotBlank()) result += Text(text.toString().trimEnd('\n'))
        return result
    }
}

object MarkdownHtml {
    private val flavour = GFMFlavourDescriptor()
    private val fileRef = Regex("<code>([A-Za-z0-9_./\\\\-]+\\.[A-Za-z][A-Za-z0-9]{0,7})(?::(\\d+)(?:[-–]\\d+)?)?</code>")

    /** Vollständiges HTML mit Chat-Stylesheet. */
    fun toHtml(markdown: String): String = ChatTheme.document(body(markdown))

    /** Nur der HTML-Inhalt (ohne Stylesheet), ohne IDE-Abhängigkeiten. */
    fun body(markdown: String): String {
        val tree = MarkdownParser(flavour, false, CancellationToken.NonCancellable).buildMarkdownTreeFromString(markdown as CharSequence)
        var html = HtmlGenerator(markdown, tree, flavour).generateHtml()
        html = html.removePrefix("<body>").removeSuffix("</body>")
        // `pfad/Datei.php:123` klickbar machen
        html = fileRef.replace(html) { m ->
            val path = m.groupValues[1]
            val line = m.groupValues[2]
            "<a href=\"oo-file:$path${if (line.isNotEmpty()) ":$line" else ""}\">${m.value}</a>"
        }
        return swingFriendly(html)
    }

    /**
     * Passt HTML-Konstrukte an, die Swings HTML-Renderer schlecht darstellt: Tabellen ohne Zellabstand
     * (sonst doppelte Rahmen), Trennlinien als Rahmen statt 3D-Linie, Task-Checkboxen als Zeichen.
     */
    private fun swingFriendly(html: String): String = html
        .replace("<table>", "<table cellspacing=\"0\">")
        .replace(HR, "<div class=\"hr\">&nbsp;</div>")
        .replace(CHECKED, "<span class=\"task-done\">☑</span>&nbsp;")
        .replace(UNCHECKED, "<span class=\"task-open\">☐</span>&nbsp;")

    private val HR = Regex("<hr\\s*/?>")
    private val CHECKED = Regex("<input type=\"checkbox\" class=\"task-list-item-checkbox\" checked[^>]*>")
    private val UNCHECKED = Regex("<input type=\"checkbox\" class=\"task-list-item-checkbox\"[^>]*>")

    fun plain(text: String): String =
        ChatTheme.document("<p>" + StringUtil.escapeXmlEntities(text.trim()).replace("\n", "<br>") + "</p>")
}
