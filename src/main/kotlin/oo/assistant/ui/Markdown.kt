package oo.assistant.ui

import com.intellij.openapi.util.text.StringUtil
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getParentOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.html.ImageGeneratingProvider
import org.intellij.markdown.html.LinkGeneratingProvider
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import java.net.URI

/** Zerlegt Markdown in Text- und Code-Segmente (Code wird mit echten IDE-Editoren dargestellt). */
object MarkdownSegments {
    sealed interface Segment
    data class Text(val markdown: String) : Segment
    /** [pathHint]: Dateipfad aus der Info-Zeile (z. B. ```php src/Foo.php) – Ziel für „Anwenden“. */
    data class Code(val language: String, val code: String, val closed: Boolean, val pathHint: String? = null) : Segment

    private val fence = Regex("^ {0,3}(```+|~~~+)\\s*([\\w#+.-]*)([^\\n]*)$")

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
            var lang = match.groupValues[2]
            val hint = CodeBlockHints.fromInfo(lang + match.groupValues[3])
            // Info-Zeile ist selbst ein Pfad ("src/Foo.php", "Foo.php"): Sprache aus der Dateiendung
            if (hint != null && lang.isNotEmpty() && hint.startsWith(lang)) lang = hint.substringAfterLast('.')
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
            result += Code(lang, code.toString().removeSuffix("\n"), closed, hint)
            i = if (closed) j + 1 else j
        }
        if (text.isNotBlank()) result += Text(text.toString().trimEnd('\n'))
        return result
    }
}

/** Ermittelt die Zieldatei eines Codeblocks aus der Info-Zeile bzw. dem vorangehenden Text. */
object CodeBlockHints {
    private const val PATH = """(?:[\w.-]+/)*[\w-][\w.-]*\.[A-Za-z][A-Za-z0-9]{0,7}"""
    private val INFO_PATH = Regex("""(?:^|[\s:="'])($PATH)(?=$|[\s:"'])""")
    private val TEXT_PATH = Regex("""`($PATH)(?::\d+(?:[-–]\d+)?)?`""")

    /** Pfad aus der Info-Zeile (```php title="src/Foo.php", ```src/Foo.php, ```php:src/Foo.php). */
    fun fromInfo(info: String): String? {
        val text = info.trim()
        if (text.isEmpty()) return null
        return INFO_PATH.findAll(text).map { it.groupValues[1] }.firstOrNull { isPlausible(it) }
    }

    /** Letzter Pfad in Backticks in den letzten beiden Zeilen vor dem Codeblock (z. B. „In `src/Foo.php`:“). */
    fun fromText(preceding: String?): String? {
        val tail = preceding?.trimEnd()?.lines()?.filter { it.isNotBlank() }?.takeLast(2)?.joinToString("\n") ?: return null
        return TEXT_PATH.findAll(tail).map { it.groupValues[1] }.lastOrNull { isPlausible(it) }
    }

    private fun isPlausible(path: String): Boolean {
        if (path.contains("..") || path.startsWith("/")) return false
        val ext = path.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext.first().isLetter()
    }
}

object MarkdownHtml {
    private val flavour = SafeGfmFlavour()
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
        html = severityLabels(html)
        // Erst Swing-Anpassungen (Task-Checkboxen sind <input>), dann alles Gefährliche entfernen
        return HtmlSanitizer.sanitize(swingFriendly(html))
    }

    /**
     * Befunde: `[hoch]` am Anfang eines Listenpunkts, einer Überschrift oder eines Absatzes wird zum farbigen Label
     * (Klassen in [ChatTheme.css]) – auch fett (`**[hoch]** …` bzw. `**[hoch] Titel**`; dann bleibt der Titel fett).
     */
    private fun severityLabels(html: String): String = SEVERITY.replace(html) { m ->
        val level = m.groupValues[3].lowercase()
        // `<strong>[hoch] Titel</strong>`: das öffnende Tag gehört zum Titel und muss erhalten bleiben
        val reopen = if (m.groupValues[2].isNotEmpty() && m.groupValues[4].isEmpty()) "<strong>" else ""
        "${m.groupValues[1]}<span class=\"sev-$level\">&nbsp;${level.replaceFirstChar { it.uppercase() }}&nbsp;</span>&nbsp;$reopen"
    }

    private val SEVERITY = Regex(
        "(<li>(?:<p>)?|<h[1-6]>|<p>)\\s*(<strong>)?\\s*\\[(hoch|mittel|niedrig|vorbestehend)\\]\\s*(</strong>)?\\s*(?:[-–:]\\s*)?",
        RegexOption.IGNORE_CASE,
    )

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

/**
 * GFM ohne aktive Inhalte: Roh-HTML aus dem Markdown wird als Text angezeigt (bis auf wenige
 * attributlose Formatierungs-Tags), Bilder werden zu normalen Links. Swing würde `<img src>` (auch
 * `file://host/share` → SMB) beim Anzeigen selbst nachladen und `<object classid>` instanziieren –
 * eine Prompt-Injection könnte so ohne Klick Daten über eine Bild-URL abfließen lassen.
 */
private class SafeGfmFlavour : GFMFlavourDescriptor() {
    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> =
        super.createHtmlGeneratingProviders(linkMap, baseURI) + mapOf<IElementType, GeneratingProvider>(
            MarkdownElementTypes.HTML_BLOCK to EscapedHtmlBlockProvider,
            MarkdownTokenTypes.HTML_BLOCK_CONTENT to EscapedHtmlTagProvider,
            MarkdownTokenTypes.HTML_TAG to EscapedHtmlTagProvider,
            MarkdownElementTypes.IMAGE to ImageAsLinkProvider(linkMap, baseURI),
        )
}

/** HTML-Block (z. B. `<div>…</div>`, `<form>`): als Text in einem Absatz, Zeilenumbrüche bleiben erhalten. */
private object EscapedHtmlBlockProvider : GeneratingProvider {
    override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.HTML_BLOCK_CONTENT -> line.append(child.getTextInNode(text))
                MarkdownTokenTypes.EOL -> {
                    lines += line.toString()
                    line.setLength(0)
                }
                // Einrückung und Zitat-Marker („> “) nicht ausgeben
                else -> {}
            }
        }
        lines += line.toString()
        val body = lines.dropLastWhile { it.isBlank() }.joinToString("<br>") { HtmlSanitizer.escape(it) }
        if (body.isNotEmpty()) visitor.consumeHtml("<p>$body</p>")
    }
}

/** Inline-HTML-Tag: nur attributlose Formatierung (`<br>`, `<b>` …) bleibt erhalten, alles andere wird Text. */
private object EscapedHtmlTagProvider : GeneratingProvider {
    private val SAFE_INLINE = Regex("<(/?)(br|b|i|em|strong|code|kbd|sub|sup|s|u)\\s*/?>", RegexOption.IGNORE_CASE)

    override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
        val tag = node.getTextInNode(text).toString()
        val safe = SAFE_INLINE.matchEntire(tag)
        visitor.consumeHtml(if (safe != null) "<${safe.groupValues[1]}${safe.groupValues[2].lowercase()}>" else HtmlSanitizer.escape(tag))
    }
}

/** `![alt](url)` → Link „Bild: alt“ auf die URL (innerhalb eines Links nur der Text), nie `<img>`. */
private class ImageAsLinkProvider(linkMap: LinkMap, baseURI: URI?) : ImageGeneratingProvider(linkMap, baseURI) {
    override fun renderLink(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode, info: LinkGeneratingProvider.RenderInfo) {
        val alt = info.label.getTextInNode(text).toString().removePrefix("[").removeSuffix("]").trim()
        val label = if (alt.isEmpty()) "Bild" else "Bild: " + HtmlSanitizer.escape(alt)
        val insideLink = node.getParentOfType(
            MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK,
        ) != null
        if (insideLink) {
            visitor.consumeHtml(label)
        } else {
            // Ziel ist vom Generator bereits HTML-maskiert; Anführungszeichen sicherheitshalber erneut
            visitor.consumeHtml("<a href=\"${info.destination.toString().replace("\"", "&quot;")}\">$label</a>")
        }
    }
}

/**
 * Zweite Verteidigungslinie für generiertes HTML: entfernt Tags, die Swing nachladen oder ausführen lässt,
 * `style`-, Ereignis- und Quell-Attribute sowie Links mit anderen Schemata als http(s), `oo-file:` oder relativ.
 */
internal object HtmlSanitizer {
    private val FORBIDDEN_TAG = Regex(
        "<\\s*/?\\s*(img|object|applet|embed|iframe|frame|frameset|form|input|button|select|option|textarea|link|meta|base|style|script|param|isindex|map|area)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val TAG = Regex("<([a-zA-Z][a-zA-Z0-9]*)(\\s[^>]*)?>")
    private val ATTRIBUTE = Regex("([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s\"'>]+))?")
    private val DROPPED_ATTRIBUTES = setOf("style", "src", "lowsrc", "dynsrc", "background", "classid", "codebase", "code", "data", "archive", "action", "formaction", "usemap")
    private val SCHEME = Regex("^([a-z][a-z0-9+.-]*):(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val KNOWN_SCHEMES = setOf("javascript", "vbscript", "data", "file", "jar", "mailto", "ftp", "smb", "ldap", "jrt")
    private val LINE_SUFFIX = Regex("^\\d+(?:[-–]\\d+)?$")
    private val NUMERIC_ENTITY = Regex("&#(x[0-9a-fA-F]+|[0-9]+);?")

    fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    fun sanitize(html: String): String {
        val withoutForbidden = FORBIDDEN_TAG.replace(html, "")
        return TAG.replace(withoutForbidden) { m ->
            val name = m.groupValues[1]
            val attributes = m.groupValues[2]
            if (attributes.isBlank()) return@replace "<$name>"
            val kept = StringBuilder()
            for (a in ATTRIBUTE.findAll(attributes)) {
                val attr = a.groupValues[1].lowercase()
                val value = a.groupValues[2]
                val keep = when {
                    attr in DROPPED_ATTRIBUTES || attr.startsWith("on") -> false
                    attr == "href" -> name.equals("a", ignoreCase = true) && isSafeHref(value.trim('"', '\''))
                    else -> true
                }
                if (keep) kept.append(' ').append(a.value)
            }
            "<$name$kept>"
        }
    }

    /** Erlaubt http(s), `oo-file:` und relative Pfade (auch `pfad/Datei.php:12`); keine Anker, keine UNC-Pfade. */
    fun isSafeHref(rawValue: String): Boolean {
        val value = decodeEntities(rawValue).filter { !it.isWhitespace() && !it.isISOControl() }.lowercase()
        if (value.isEmpty() || value.startsWith("#")) return false
        if (value.startsWith("http://") || value.startsWith("https://") || value.startsWith("oo-file:")) return true
        if (value.startsWith("//") || value.startsWith("\\\\") || value.startsWith("/\\") || value.startsWith("\\/")) return false
        val scheme = SCHEME.find(value) ?: return true
        // „Datei.php:12“ ist kein Schema, sondern eine Zeilenangabe
        return scheme.groupValues[1] !in KNOWN_SCHEMES && LINE_SUFFIX.matches(scheme.groupValues[2])
    }

    private fun decodeEntities(value: String): String = NUMERIC_ENTITY.replace(value) { m ->
        val code = m.groupValues[1]
        val cp = if (code.startsWith("x") || code.startsWith("X")) code.substring(1).toIntOrNull(16) else code.toIntOrNull()
        if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else ""
    }
        .replace("&colon;", ":", ignoreCase = true)
        .replace("&tab;", "", ignoreCase = true)
        .replace("&newline;", "", ignoreCase = true)
        .replace("&sol;", "/", ignoreCase = true)
        .replace("&bsol;", "\\", ignoreCase = true)
        .replace("&amp;", "&", ignoreCase = true)
}
