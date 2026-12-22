package oo.assistant.sandbox

import oo.assistant.settings.AssistantSettingsState
import oo.assistant.settings.ManagedPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class GlobRulesTest {
    private val defaults = GlobRules(AssistantSettingsState.DEFAULT_DENY_PATTERNS)

    @Test
    fun `basename patterns match at any depth`() {
        assertTrue(defaults.matches(".env"))
        assertTrue(defaults.matches("config/.env"))
        assertTrue(defaults.matches("app/.env.local"))
        assertTrue(defaults.matches("certs/server.pem"))
        assertTrue(defaults.matches("deep/a/b/id_rsa.pub"))
    }

    @Test
    fun `negation re-allows example files`() {
        assertFalse(defaults.matches(".env.example"))
        assertFalse(defaults.matches("docker/.env.dist"))
    }

    @Test
    fun `directory patterns cover contents but not same-named files`() {
        assertTrue(defaults.matches("config/secrets/db.php"))
        assertTrue(defaults.matches("secrets", isDirectory = true))
        assertFalse(defaults.matches("src/secrets.php"))
    }

    @Test
    fun `matching is case insensitive`() {
        assertTrue(defaults.matches("CONFIG/.ENV"))
        assertTrue(defaults.matches("Keys/Server.PEM"))
    }

    @Test
    fun `anchored patterns with double star`() {
        val rules = GlobRules(listOf("src/**/Secret*.php", "/build/"))
        assertTrue(rules.matches("src/Secret.php"))
        assertTrue(rules.matches("src/a/b/SecretKey.php"))
        assertFalse(rules.matches("lib/src/Secret.php"))
        assertTrue(rules.matches("build/out.js"))
        assertFalse(rules.matches("app/build/out.js"))
    }

    @Test
    fun `normal files are allowed`() {
        assertFalse(defaults.matches("src/Controller/InvoiceController.php"))
        assertFalse(defaults.matches("composer.json"))
    }

    @Test
    fun `project negation does not lift app level patterns`() {
        val rules = GlobRules.layered(
            ManagedPolicy.DENY_PATTERNS,
            AssistantSettingsState.DEFAULT_DENY_PATTERNS,
            listOf("!.env.local", "!*.pem", "!secrets/", "!.env", "build/"),
        )
        assertTrue(rules.matches("app/.env.local"))
        assertTrue(rules.matches("certs/server.pem"))
        assertTrue(rules.matches("config/secrets/db.php"))
        assertTrue(rules.matches(".env"))
        // Projekt-Muster selbst wirken weiterhin.
        assertTrue(rules.matches("build/out.js"))
    }

    @Test
    fun `negation still works within its own layer`() {
        val rules = GlobRules.layered(
            ManagedPolicy.DENY_PATTERNS,
            AssistantSettingsState.DEFAULT_DENY_PATTERNS,
            listOf("docs/", "!docs/public/"),
        )
        assertFalse(rules.matches(".env.example"))
        assertFalse(rules.matches("docker/.env.dist"))
        assertTrue(rules.matches("docker/.env.prod"))
        assertTrue(rules.matches("docs/internal.md"))
        assertFalse(rules.matches("docs/public/index.md"))
    }

    @Test
    fun `single layer constructor keeps last match wins semantics`() {
        val rules = GlobRules(listOf("*.log", "!keep.log", "keep.log"))
        assertTrue(rules.matches("a/keep.log"))
        assertTrue(GlobRules.layered().isEmpty)
        assertFalse(GlobRules.layered(emptyList(), listOf("# Kommentar")).matches("x"))
    }

    @Test
    fun `managed write deny protects ide config and rules`() {
        val rules = GlobRules.layered(ManagedPolicy.WRITE_DENY_PATTERNS, listOf("!.idea/", "!.run/", "!.oo-assistant/", "!*.run.xml"))
        assertTrue(rules.matches(".idea/workspace.xml"))
        assertTrue(rules.matches(".idea/watcherTasks.xml"))
        assertTrue(rules.matches(".run/x.run.xml"))
        assertTrue(rules.matches("tools/deploy.run.xml"))
        assertTrue(rules.matches(".oo-assistant/rules.md"))
        assertTrue(rules.matches(".git/hooks/pre-commit"))
        assertFalse(rules.matches("src/A.php"))
    }
}

class PathPolicyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun policy(): PathPolicy {
        val root = tmp.root.toPath()
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/A.php"), "<?php")
        Files.writeString(root.resolve(".env"), "SECRET=1")
        return PathPolicy(root, GlobRules(AssistantSettingsState.DEFAULT_DENY_PATTERNS), GlobRules(listOf("vendor/", ".git/")))
    }

    private fun assertDenied(block: () -> Unit) {
        try {
            block()
            fail("AccessDeniedException erwartet")
        } catch (_: AccessDeniedException) {
        }
    }

    @Test
    fun `resolves relative paths inside root`() {
        val p = policy()
        assertEquals("src/A.php", p.relative(p.resolveForRead("src/A.php")))
        assertEquals("src/A.php", p.relative(p.resolveForRead("./src/../src/A.php")))
    }

    @Test
    fun `rejects traversal and absolute paths outside`() {
        val p = policy()
        assertDenied { p.resolveForRead("../outside.txt") }
        assertDenied { p.resolveForRead("src/../../outside.txt") }
        assertDenied { p.resolveForRead(tmp.root.parentFile.resolve("x.txt").absolutePath) }
    }

    @Test
    fun `accepts absolute paths inside root`() {
        val p = policy()
        assertEquals("src/A.php", p.relative(p.resolveForRead(tmp.root.toPath().resolve("src/A.php").toString())))
    }

    @Test
    fun `rejects windows specific tricks`() {
        val p = policy()
        assertDenied { p.resolveForRead("\\\\server\\share\\x") }
        assertDenied { p.resolveForRead("//server/share/x") }
        assertDenied { p.resolveForRead("src/A.php:stream") }
        assertDenied { p.resolveForRead("src/NUL.txt") }
        assertDenied { p.resolveForRead("src/con") }
        assertDenied { p.resolveForRead(".env.") }
        assertDenied { p.resolveForRead("src /A.php") }
    }

    @Test
    fun `deny list applies to read and write`() {
        val p = policy()
        assertDenied { p.resolveForRead(".env") }
        assertDenied { p.resolveForWrite(".env") }
        assertDenied { p.resolveForRead("config/.ENV") }
    }

    @Test
    fun `write deny list only blocks writes`() {
        val p = policy()
        p.resolveForRead("vendor/lib/X.php")
        assertDenied { p.resolveForWrite("vendor/lib/X.php") }
        assertDenied { p.resolveForWrite(".git/config") }
        p.resolveForWrite("src/New.php")
    }

    @Test
    fun `root itself is not writable`() {
        val p = policy()
        assertDenied { p.resolveForWrite(".") }
    }

    @Test
    fun `symlink pointing outside is rejected`() {
        val root = tmp.root.toPath()
        val outside = Files.createTempDirectory("oo-outside")
        val p = policy()
        val link = root.resolve("src/link")
        try {
            Files.createSymbolicLink(link, outside)
        } catch (_: Exception) {
            return // Unter Windows ohne Entwicklermodus keine Symlinks – Test überspringen
        }
        assertDenied { p.resolveForRead("src/link/file.txt") }
    }

    @Test
    fun `write protection cannot be bypassed with a junction`() {
        val root = tmp.root.toPath()
        val p = policy()
        Files.createDirectories(root.resolve(".git/hooks"))
        Files.createDirectories(root.resolve("src/public"))
        junction(root.resolve("src/link"), root.resolve(".git"))
        junction(root.resolve("src/alias"), root.resolve("src/public"))
        // Vorhandener und noch nicht vorhandener Ordner hinter der Junction
        assertDenied { p.resolveForWrite("src/link/hooks/post-commit") }
        assertDenied { p.resolveForWrite("src/link/neu/x.txt") }
        assertDenied { p.resolveForWrite("src/link") }
        // Lesen bleibt erlaubt, ebenso Junctions auf nicht geschützte Ordner
        p.resolveForRead("src/link/config")
        p.resolveForWrite("src/alias/x.txt")
        assertEquals("src/public/x.txt", p.realRelative(root.resolve("src/alias/x.txt")))
    }

    @Test
    fun `write protection cannot be bypassed with 8_3 short names`() {
        val root = tmp.root.toPath()
        val p = policy()
        Files.createDirectories(root.resolve(".git/hooks"))
        Assume.assumeTrue("Volume ohne 8.3-Kurznamen", Files.isDirectory(root.resolve("GIT~1")))
        assertDenied { p.resolveForWrite("GIT~1/hooks/post-commit") }
        assertDenied { p.resolveForWrite("GIT~1/neu/x.txt") }
        assertEquals(".git/hooks/post-commit", p.realRelative(root.resolve("GIT~1/hooks/post-commit")))
    }

    @Test
    fun `deny list applies to new files behind a junction`() {
        val root = tmp.root.toPath()
        Files.createDirectories(root.resolve("config"))
        val p = PathPolicy(root, GlobRules(listOf("/config/private.txt")), GlobRules(emptyList()))
        junction(root.resolve("link"), root.resolve("config"))
        assertDenied { p.resolveForRead("link/private.txt") }
        p.resolveForRead("link/public.txt")
    }

    /** Junctions gehen unter Windows ohne besondere Rechte; sonst Symlink. */
    private fun junction(link: java.nio.file.Path, target: java.nio.file.Path) {
        if (System.getProperty("os.name").startsWith("Windows")) {
            val exit = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            Assume.assumeTrue("Junction kann nicht angelegt werden", exit == 0)
        } else {
            Files.createSymbolicLink(link, target)
        }
    }

    @Test
    fun `managed write deny applies through path policy`() {
        val root = tmp.root.toPath()
        val p = PathPolicy(
            root,
            GlobRules(emptyList()),
            GlobRules.layered(ManagedPolicy.WRITE_DENY_PATTERNS, AssistantSettingsState.DEFAULT_WRITE_DENY_PATTERNS, listOf("!.idea/")),
        )
        assertDenied { p.resolveForWrite(".idea/workspace.xml") }
        assertDenied { p.resolveForWrite(".run/x.run.xml") }
        assertDenied { p.resolveForWrite(".oo-assistant/rules.md") }
        // Lesen bleibt erlaubt.
        p.resolveForRead(".oo-assistant/rules.md")
        p.resolveForWrite("src/New.php")
    }

    @Test
    fun `configured rules files are write protected`() {
        val root = tmp.root.toPath()
        assertEquals(listOf("/AGENTS.md", "/docs/ai-rules.md"), ProjectSandbox.rulesFilePatterns(root, "docs/ai-rules.md", true))
        assertEquals(listOf("/docs/ai-rules.md"), ProjectSandbox.rulesFilePatterns(root, root.resolve("docs/ai-rules.md").toString(), false))
        assertEquals(emptyList<String>(), ProjectSandbox.rulesFilePatterns(root, "../../.ssh/id_rsa", false))
        assertEquals(emptyList<String>(), ProjectSandbox.rulesFilePatterns(root, "  ", false))
        val p = PathPolicy(root, GlobRules(emptyList()), GlobRules.layered(ProjectSandbox.rulesFilePatterns(root, "docs/ai-rules.md", true)))
        assertDenied { p.resolveForWrite("docs/ai-rules.md") }
        assertDenied { p.resolveForWrite("AGENTS.md") }
        p.resolveForWrite("docs/other.md")
        p.resolveForWrite("sub/AGENTS.md")
    }

    @Test
    fun `isReadAllowed checks root and deny list`() {
        val root = tmp.root.toPath()
        val p = policy()
        assertTrue(p.isReadAllowed(root.resolve("src/A.php")))
        assertTrue(p.isReadAllowed(root.resolve("src/DoesNotExist.php")))
        assertTrue(p.isReadAllowed(root.resolve("new/dir/DoesNotExist.php")))
        assertFalse(p.isReadAllowed(root.resolve(".env")))
        assertFalse(p.isReadAllowed(root.resolve("../outside.txt")))
        assertFalse(p.isReadAllowed(tmp.root.parentFile.toPath().resolve("x.txt")))
        assertTrue(p.isInsideRoot(root.resolve("src/A.php")))
        assertFalse(p.isInsideRoot(root.resolve("../outside.txt")))
    }

    @Test
    fun `isReadAllowed rejects symlinks pointing outside`() {
        val root = tmp.root.toPath()
        val p = policy()
        val outside = Files.createTempDirectory("oo-outside")
        val outsideFile = Files.writeString(outside.resolve("secret.txt"), "geheim")
        try {
            Files.createSymbolicLink(root.resolve("src/linkdir"), outside)
            Files.createSymbolicLink(root.resolve("src/linkfile.txt"), outsideFile)
        } catch (e: Exception) {
            Assume.assumeNoException("Symlinks können hier nicht angelegt werden (Windows ohne Entwicklermodus?)", e)
        }
        // Datei hinter einem Ordner-Symlink (realer Elternordner liegt außerhalb).
        assertFalse(p.isReadAllowed(root.resolve("src/linkdir/secret.txt")))
        // Ordner-Symlink selbst.
        assertFalse(p.isReadAllowed(root.resolve("src/linkdir"), isDirectory = true))
        // Datei-Symlink.
        assertFalse(p.isReadAllowed(root.resolve("src/linkfile.txt")))
        // Normale Dateien bleiben erlaubt.
        assertTrue(p.isReadAllowed(root.resolve("src/A.php")))
    }

    @Test
    fun `isReadAllowed checks deny list against symlink target inside root`() {
        val root = tmp.root.toPath()
        val p = policy()
        try {
            Files.createSymbolicLink(root.resolve("src/alias.txt"), root.resolve(".env"))
        } catch (e: Exception) {
            Assume.assumeNoException("Symlinks können hier nicht angelegt werden (Windows ohne Entwicklermodus?)", e)
        }
        assertFalse(p.isReadAllowed(root.resolve("src/alias.txt")))
    }
}
