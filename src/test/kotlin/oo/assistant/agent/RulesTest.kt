package oo.assistant.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontmatterTest {

    @Test
    fun `parses scalars, inline and block lists`() {
        val parsed = Frontmatter.parse(
            """
            ---
            Description: "Legacy-Regeln"
            applies_to: [src/Legacy/, '*.twig']
            globs:
              - templates/
              - "*.phtml"
            # Kommentar
            ---
            Inhalt
            """.trimIndent(),
        )
        assertEquals("Legacy-Regeln", parsed.value("description"))
        assertEquals(listOf("src/Legacy/", "*.twig"), parsed.list("applies_to"))
        assertEquals(listOf("templates/", "*.phtml"), parsed.list("globs"))
        assertEquals("Inhalt", parsed.body)
    }

    @Test
    fun `trailing comments are removed outside quotes`() {
        val parsed = Frontmatter.parse(
            """
            ---
            description: Don't touch C# files # Hinweis
            title: "Ticket # 12"   # Kommentar
            applies_to: [src/, "a # b/"] # Liste
            globs: # folgt als Block
              - "*.twig"   # Templates
              - templates/ # mehr
            ---
            Inhalt # bleibt
            """.trimIndent(),
        )
        assertEquals("Don't touch C# files", parsed.value("description"))
        assertEquals("Ticket # 12", parsed.value("title"))
        assertEquals(listOf("src/", "a # b/"), parsed.list("applies_to"))
        assertEquals(listOf("*.twig", "templates/"), parsed.list("globs"))
        assertEquals("Inhalt # bleibt", parsed.body)
    }

    @Test
    fun `text without frontmatter is returned unchanged`() {
        assertEquals("# Titel\n---\nText", Frontmatter.parse("# Titel\n---\nText").body)
        // Nicht geschlossenes Frontmatter: kein Frontmatter
        val open = Frontmatter.parse("---\nkey: value\nText")
        assertTrue(open.fields.isEmpty())
    }
}

class ScopedRulesTest {

    private fun rule(content: String) = RulesLoader.parseRule(".oo-assistant/rules/legacy.md", content)!!

    @Test
    fun `apply mode follows frontmatter`() {
        assertEquals(RuleApply.ALWAYS, rule("Immer gültig").apply)
        val files = rule("---\napplies_to: \"src/Legacy/, *.twig\"\n---\nNur Legacy")
        assertEquals(RuleApply.FILES, files.apply)
        assertEquals(listOf("src/Legacy/", "*.twig"), files.patterns)
        assertEquals("legacy", files.name)
        assertEquals("Nur Legacy", files.text)
        assertEquals(RuleApply.MANUAL, rule("---\napply: manual\ndescription: Bei Bedarf\n---\nText").apply)
        // "files" ohne Muster kann nie greifen – wird manuell
        assertEquals(RuleApply.MANUAL, rule("---\napply: files\n---\nText").apply)
        assertNull(RulesLoader.parseRule("x.md", "---\napply: manual\n---\n   "))
    }

    @Test
    fun `README example is parsed as documented`() {
        val header = "---\napplies_to: \"src/Legacy/, *.twig\"   # gitignore-Syntax; ohne Angabe gilt die Regel immer\n"
        val files = rule(header + "description: Regeln für Legacy-Code\n---\nKeine neuen Abhängigkeiten")
        assertEquals(RuleApply.FILES, files.apply)
        assertEquals(listOf("src/Legacy/", "*.twig"), files.patterns)
        assertTrue(files.matches("src/Legacy/Old/Invoice.php"))
        assertTrue(files.matches("templates/base.html.twig"))
        val manual = rule(header + "apply: manual                       # optional: nur auf Anforderung\n---\nText")
        assertEquals(RuleApply.MANUAL, manual.apply)
    }

    @Test
    fun `file rules match by gitignore patterns`() {
        val files = rule("---\napplies_to: \"src/Legacy/, *.twig\"\n---\nNur Legacy")
        assertTrue(files.matches("src/Legacy/Old/Invoice.php"))
        assertTrue(files.matches("templates/base.html.twig"))
        assertFalse(files.matches("src/Modern/Invoice.php"))
        // Manuelle Regeln greifen nie automatisch
        assertFalse(rule("---\napply: manual\napplies_to: src/\n---\nText").matches("src/A.php"))
    }

    @Test
    fun `injection skips rules already in the sent history`() {
        val legacy = rule("---\napplies_to: src/Legacy/\n---\nLegacy")
        val twig = RulesLoader.parseRule(".oo-assistant/rules/twig.md", "---\napplies_to: \"*.twig\"\n---\nTwig")!!
        val sent = listOf("<context>\n" + RuleInjection.render(legacy) + "</context>")
        val injected = RuleInjection.injectedNames(sent)
        assertEquals(setOf("legacy"), injected)
        val paths = listOf("src/Legacy/A.php", "view.twig")
        assertEquals(listOf(twig), RuleInjection.matching(listOf(legacy, twig), paths, injected))
        assertEquals(listOf(legacy, twig), RuleInjection.matching(listOf(legacy, twig), paths, emptySet()))
    }

    @Test
    fun `rendered rules are capped`() {
        val huge = RulesLoader.parseRule("big.md", "---\napplies_to: src/\n---\n" + "x".repeat(50_000))!!
        val other = RulesLoader.parseRule("other.md", "---\napplies_to: src/\n---\nklein")!!
        val out = RuleInjection.renderAll(listOf(huge, other))
        assertTrue(out.length <= RuleInjection.MAX_CHARS + 200)
        assertTrue(out.contains("[Regel gekürzt]"))
        assertTrue(out.startsWith("<project_rule name=\"big\" applies_to=\"src/\">"))
    }
}
