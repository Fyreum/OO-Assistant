package oo.assistant.sandbox

import oo.assistant.settings.AssistantSettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
}
