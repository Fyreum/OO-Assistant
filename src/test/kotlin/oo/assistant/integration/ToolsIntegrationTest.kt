package oo.assistant.integration

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.changes.ChangeTracker
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolContext
import oo.assistant.tools.read.FindFilesTool
import oo.assistant.tools.read.ReadFileTool
import oo.assistant.tools.read.ReadSymbolTool
import oo.assistant.tools.read.SearchInFileTool
import oo.assistant.tools.write.EditFileTool
import oo.assistant.tools.write.ReplaceSymbolTool
import oo.assistant.tools.write.WriteFileTool
import java.nio.file.Path

/** Tools gegen ein echtes Projekt auf der Platte (Sandbox braucht reale Pfade). */
class ToolsIntegrationTest : HeavyPlatformTestCase() {

    private lateinit var root: VirtualFile
    private var callNumber = 0

    /** Tools wechseln selbst auf den EDT – Test darf ihn nicht blockieren. */
    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        val base = Path.of(project.basePath!!)
        java.nio.file.Files.createDirectories(base)
        root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
        WriteAction.runAndWait<Exception> { PsiTestUtil.addContentRoot(module, root) }
        write("src/Invoice.php", bigPhpClass())
        write(".env", "SECRET=1")
        write("src/small.txt", "eins\nzwei\ndrei\n")
    }

    private fun write(rel: String, content: String): VirtualFile = WriteAction.computeAndWait<VirtualFile, Exception> {
        val file = VfsUtil.createDirectoryIfMissing(root, rel.substringBeforeLast('/', "")) ?: root
        val vf = (if (rel.contains('/')) file else root).createChildData(this, rel.substringAfterLast('/'))
        VfsUtil.saveText(vf, content)
        vf
    }

    private fun ctx() = ToolContext(
        project, ProjectSandbox.get(project), ChangeTracker.get(project), runId = 1, conversationId = "test",
        settings = AssistantSettings.get(), readCache = ReadCache(), callNumber = ++callNumber, confirm = { true },
    )

    private fun args(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) ->
            when (v) {
                is String -> put(k, v)
                is Int -> put(k, v)
                is Boolean -> put(k, v)
                is JsonObject -> put(k, v)
                is kotlinx.serialization.json.JsonArray -> put(k, v)
            }
        }
    }

    fun testLargeFileReturnsOutlineInsteadOfContent() = runBlocking {
        val result = ReadFileTool().execute(ctx(), args("path" to "src/Invoice.php"))
        assertFalse(result.text, result.isError)
        assertTrue(result.text, result.text.contains("große Datei"))
        assertTrue(result.text, result.text.contains("method42"))
        assertFalse(result.text, result.text.contains("return 42;"))
    }

    fun testReadWindowAndDedup() = runBlocking {
        val first = ReadFileTool().execute(ctx(), args("path" to "src/Invoice.php", "offset" to 10, "limit" to 5))
        assertTrue(first.text, first.text.contains("Zeilen 10–14"))
        val cache = ReadCache()
        val c1 = ctx().let { ToolContext(it.project, it.sandbox, it.changes, 1, "t", it.settings, cache, 1, it.confirm) }
        val c2 = ctx().let { ToolContext(it.project, it.sandbox, it.changes, 1, "t", it.settings, cache, 2, it.confirm) }
        ReadFileTool().execute(c1, args("path" to "src/small.txt"))
        val again = ReadFileTool().execute(c2, args("path" to "src/small.txt"))
        assertTrue(again.text, again.text.contains("unverändert seit Tool-Aufruf #1"))
    }

    fun testAskUserWaitsForAnswerAndSkip() = runBlocking {
        val json = """{"questions":[{"question":"Welche DB?","header":"Datenbank","multiSelect":false,
            "options":[{"label":"MySQL","description":"a"},{"label":"Postgres","description":"b"}]}]}"""
        val input = kotlinx.serialization.json.Json.parseToJsonElement(json) as JsonObject
        var asked = 0
        val answering = ctx().let {
            ToolContext(it.project, it.sandbox, it.changes, 1, "t", it.settings, it.readCache, 1, it.confirm, askUser = { q ->
                asked = q.size
                oo.assistant.chat.QuestionResponse.Answered(listOf(oo.assistant.chat.QuestionAnswer(emptyList(), "SQLite")))
            })
        }
        val result = oo.assistant.tools.AskUserTool().execute(answering, input)
        assertEquals(1, asked)
        assertEquals("beantwortet", result.summary)
        assertTrue(result.text, result.text.contains("A1: custom answer: SQLite"))

        val skipping = ctx().let {
            ToolContext(it.project, it.sandbox, it.changes, 1, "t", it.settings, it.readCache, 2, it.confirm, askUser = { oo.assistant.chat.QuestionResponse.Skipped })
        }
        assertEquals("übersprungen", oo.assistant.tools.AskUserTool().execute(skipping, input).summary)
        assertTrue(oo.assistant.tools.ToolRegistry.tools(project).any { it.name == "ask_user" })
    }

    fun testReadSymbol() = runBlocking {
        val result = ReadSymbolTool().execute(ctx(), args("path" to "src/Invoice.php", "symbol" to "Invoice::method42"))
        assertFalse(result.text, result.isError)
        assertTrue(result.text, result.text.contains("return 42;"))
        assertFalse(result.text, result.text.contains("return 41;"))
    }

    fun testSearchInFile() = runBlocking {
        val result = SearchInFileTool().execute(ctx(), args("path" to "src/Invoice.php", "query" to "return 77;", "context" to 0))
        assertTrue(result.text, result.text.contains("1 Treffer"))
    }

    fun testSearchInFileCatastrophicRegexReturnsErrorInsteadOfHanging() = runBlocking {
        write("src/redos.txt", "a".repeat(40) + "!\n")
        val start = System.nanoTime()
        val result = SearchInFileTool().execute(ctx(), args("path" to "src/redos.txt", "query" to "((a+)+)+b", "regex" to true))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(result.text, result.isError)
        assertTrue(result.text, result.text.contains("zu aufwendig"))
        assertTrue("Abbruch zu spät: $elapsedMs ms", elapsedMs < 15_000)

        // Zu lange Suchbegriffe werden abgelehnt
        try {
            SearchInFileTool().execute(ctx(), args("path" to "src/small.txt", "query" to "x".repeat(1001)))
            fail("Überlanger Suchbegriff muss abgelehnt werden")
        } catch (_: oo.assistant.sandbox.ToolInputException) {
        }
    }

    fun testDenyListBlocksReadAndSearch() = runBlocking {
        try {
            ReadFileTool().execute(ctx(), args("path" to ".env"))
            fail("Zugriff auf .env muss verweigert werden")
        } catch (_: AccessDeniedException) {
        }
        val files = FindFilesTool().execute(ctx(), args("pattern" to "*env*"))
        assertFalse(files.text, files.text.contains(".env"))
    }

    fun testAiIgnoreAddsDenyLayerAndIsWriteProtected() = runBlocking {
        val sandbox = ProjectSandbox.get(project)
        val small = root.findFileByRelativePath("src/small.txt")!!
        assertTrue(sandbox.isReadAllowed(small))
        // `!.env` darf die globale Sperre nicht aufheben
        write(".aiignore", "# KI-Ausschlüsse\nsrc/small.txt\n!.env\n")
        assertFalse(sandbox.isReadAllowed(small))
        try {
            ReadFileTool().execute(ctx(), args("path" to ".env"))
            fail(".env muss gesperrt bleiben")
        } catch (_: AccessDeniedException) {
        }
        try {
            sandbox.resolveForWrite(".aiignore")
            fail(".aiignore muss für den Agenten schreibgeschützt sein")
        } catch (_: AccessDeniedException) {
        }
        // Änderung greift ohne Neustart
        WriteAction.runAndWait<Exception> { VfsUtil.saveText(root.findChild(".aiignore")!!, "") }
        assertTrue(sandbox.isReadAllowed(small))
    }

    fun testScopedRulesPromptsAndInjection() = runBlocking {
        write(".oo-assistant/rules/always.md", "Immer: PSR-12.")
        write(".oo-assistant/rules/legacy.md", "---\napplies_to: \"src/*.txt\"\ndescription: Legacy\n---\nKeine neuen Abhängigkeiten.")
        write(".oo-assistant/rules/release.md", "---\napply: manual\n---\nRelease-Checkliste.")
        write(".oo-assistant/prompts/tests.md", "---\nmode: plan\n---\nEigene Tests: \$ARGUMENTS")
        write(".oo-assistant/prompts/pr.md", "PR-Beschreibung schreiben.")

        val rules = oo.assistant.agent.RulesLoader.load(project)
        assertTrue(rules.text, rules.text.contains("Immer: PSR-12."))
        assertFalse(rules.text.contains("Keine neuen Abhängigkeiten"))
        assertEquals(setOf("legacy", "release"), rules.scoped.map { it.name }.toSet())

        val commands = oo.assistant.chat.PromptLibrary.load(project).associateBy { it.name }
        assertEquals(oo.assistant.chat.PromptCommand.Source.PROJECT, commands.getValue("tests").source)
        assertEquals(oo.assistant.chat.ChatMode.PLAN, commands.getValue("tests").mode)
        assertTrue(commands.containsKey("pr"))
        assertEquals(oo.assistant.chat.PromptCommand.Source.BUILTIN, commands.getValue("explain").source)

        // Anhang passt auf das Dateimuster → Regel im <context>; manuelle Regel nur auf Anforderung
        val withFile = oo.assistant.chat.ContextComposer.compose(
            project, oo.assistant.chat.ChatMode.ASK, "Frage", listOf(oo.assistant.chat.AttachmentRef("src/small.txt")), null, emptyList(),
            rules = rules.scoped, injectedRules = emptySet(),
        )
        assertTrue(withFile.content, withFile.content.contains("<project_rule name=\"legacy\""))
        assertFalse(withFile.content.contains("Release-Checkliste"))
        val again = oo.assistant.chat.ContextComposer.compose(
            project, oo.assistant.chat.ChatMode.ASK, "Frage", listOf(oo.assistant.chat.AttachmentRef("src/small.txt")), null, emptyList(),
            rules = rules.scoped, injectedRules = setOf("legacy"),
        )
        assertFalse(again.content.contains("<project_rule"))
        val manual = oo.assistant.chat.ContextComposer.compose(
            project, oo.assistant.chat.ChatMode.ASK, "Frage #rule:release",
            oo.assistant.chat.ContextTokens.attachments("#rule:release #rule:fehlt"), null, emptyList(),
            rules = rules.scoped, injectedRules = emptySet(),
        )
        assertTrue(manual.content, manual.content.contains("Release-Checkliste"))
        assertEquals(1, manual.warnings.size)
    }

    fun testEditAndRejectRestoresOriginal() = runBlocking {
        val tracker = ChangeTracker.get(project)
        val edits = buildJsonArray {
            add(buildJsonObject { put("old_text", "return 42;"); put("new_text", "return 4242;") })
        }
        val result = EditFileTool().execute(ctx(), args("path" to "src/Invoice.php", "edits" to edits))
        assertFalse(result.text, result.isError)
        assertTrue(result.text, result.text.contains("return 4242;"))
        assertEquals(1, tracker.pendingChanges().size)

        tracker.rejectAll()
        val text = docText("src/Invoice.php")
        assertTrue(text.contains("return 42;"))
        assertFalse(text.contains("return 4242;"))
        assertTrue(tracker.pendingChanges().isEmpty())
    }

    fun testReplaceSymbolAndWriteFileRules() = runBlocking {
        val r = ReplaceSymbolTool().execute(ctx(), args(
            "path" to "src/Invoice.php", "symbol" to "Invoice::method3",
            "new_code" to "    public function method3(): int\n    {\n        return 333;\n    }",
        ))
        assertFalse(r.text, r.isError)
        assertTrue(docText("src/Invoice.php").contains("return 333;"))

        // Große Datei darf nicht komplett überschrieben werden
        try {
            WriteFileTool().execute(ctx(), args("path" to "src/Invoice.php", "content" to "<?php"))
            fail("write_file auf große Datei muss abgelehnt werden")
        } catch (e: oo.assistant.sandbox.ToolInputException) {
            assertTrue(e.message!!.contains("gesperrt"))
        }
        // Neue Datei anlegen, inkl. Ordner
        val created = WriteFileTool().execute(ctx(), args("path" to "src/New/Thing.php", "content" to "<?php\n"))
        assertFalse(created.text, created.isError)
        assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, "src/New/Thing.php")))
        ChangeTracker.get(project).rejectAll()
        assertNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, "src/New/Thing.php")))
    }

    fun testIndexBasedTools() = runBlocking {
        write("src/Broken.php", "<?php\nclass Broken {\n  public function x() { return \$undefinedVar }\n}\n")
        write("src/Payable.php", "<?php\n\nnamespace App;\n\ninterface Payable\n{\n    public function pay(): void;\n}\n")
        write("src/Loggable.php", "<?php\n\nnamespace App;\n\ntrait Loggable\n{\n    public function log(): void {}\n}\n")
        com.intellij.openapi.project.DumbService.getInstance(project).waitForSmartMode()

        val text = oo.assistant.tools.read.SearchTextTool().execute(ctx(), args("query" to "return 77;", "file_mask" to "*.php"))
        assertTrue(text.text, text.text.contains("src/Invoice.php:"))

        val symbol = oo.assistant.tools.read.SearchSymbolTool().execute(ctx(), args("query" to "Invoice"))
        assertTrue(symbol.text, symbol.text.contains("src/Invoice.php"))

        val info = oo.assistant.php.PhpClassInfoTool().execute(ctx(), args("name" to "App\\Invoice"))
        assertTrue(info.text, info.text.contains("method120"))

        // Interfaces und Traits auch per Kurzname
        val iface = oo.assistant.php.PhpClassInfoTool().execute(ctx(), args("name" to "Payable"))
        assertTrue(iface.text, iface.text.contains("interface \\App\\Payable"))
        val trait = oo.assistant.php.PhpClassInfoTool().execute(ctx(), args("name" to "Loggable"))
        assertTrue(trait.text, trait.text.contains("trait \\App\\Loggable"))

        val problems = oo.assistant.tools.read.GetProblemsTool().execute(ctx(), args("path" to "src/Broken.php"))
        assertFalse(problems.text, problems.isError)
        assertTrue(problems.text, problems.text.contains("ERROR"))
    }

    /** Auch die Kurzinfos zu composer.json/package.json im Projektkontext beachten Sperren. */
    fun testProjectContextSkipsProtectedManifests() = runBlocking {
        write("composer.json", """{"name":"acme/shop","require":{"php":"^8.3"}}""")
        write("package.json", """{"dependencies":{"vue":"3"}}""")
        val open = oo.assistant.agent.ProjectContextBuilder.build(project)
        assertTrue(open, open.contains("acme/shop") && open.contains("vue"))
        write(".aiignore", "composer.json\npackage.json\n")
        val blocked = oo.assistant.agent.ProjectContextBuilder.build(project)
        assertFalse(blocked, blocked.contains("acme/shop") || blocked.contains("vue") || blocked.contains("composer.json"))
    }

    /** Eine umbenannte Datei darf den Inhalt ihres gesperrten alten Pfads nicht in den Diff bringen. */
    fun testDiffHidesContentOfProtectedOldPath() = runBlocking {
        fun revision(rel: String, content: String) = com.intellij.openapi.vcs.changes.SimpleContentRevision(
            content, com.intellij.vcsUtil.VcsUtil.getFilePath(Path.of(project.basePath!!, rel).toString(), false), "1",
        )
        fun diffOf(from: String) = runBlocking {
            oo.assistant.vcs.DiffCollector.collect(project, listOf(
                com.intellij.openapi.vcs.changes.Change(revision(from, "geheim=1\n"), revision("src/config.txt", "geheim=2\n")),
            ))
        }
        val hidden = diffOf(".env")
        assertFalse(hidden, hidden.contains("geheim"))
        assertTrue(hidden, hidden.contains("src/config.txt"))
        assertTrue(diffOf("src/old.txt").contains("geheim=1"))
    }

    /** Hash eines Anhangs: gleich, ob die Datei als Dokument geöffnet ist (LF) oder von der Platte kommt (CRLF). */
    fun testTextNormalizesLineEndings() {
        val file = write("src/crlf.txt", "a\r\nb\r\n")
        assertTrue(String(file.contentsToByteArray()).contains("\r\n"))
        val text = com.intellij.openapi.application.runReadActionBlocking {
            assertNull(FileDocumentManager.getInstance().getCachedDocument(file))
            oo.assistant.tools.ToolSupport.text(file)
        }
        assertEquals("a\nb\n", text)
        assertEquals(docText("src/crlf.txt"), text)
    }

    fun testUndoGroupsDifferBetweenChats() {
        val group = oo.assistant.tools.write.FileWrites::undoGroup
        assertEquals(group("a", 1), group("a", 1))
        assertFalse(group("a", 1) == group("b", 1))
        assertFalse(group("a", 1) == group("a", 2))
    }

    fun testMcpConfirmationShowsAllArguments() = runBlocking {
        val tool = oo.assistant.mcp.McpAgentTool(
            oo.assistant.mcp.McpServerConfig(id = "x", name = "Jira", url = "http://127.0.0.1:1/mcp", access = oo.assistant.mcp.McpAccess.WRITE, confirmWrites = true),
            oo.assistant.mcp.McpTool("create", null, "", JsonObject(emptyMap()), readOnly = null),
        )
        var shown: Pair<String, String>? = null
        val base = ctx()
        val ctx = ToolContext(
            base.project, base.sandbox, base.changes, 1, "t", base.settings, base.readCache, 1, base.confirm,
            confirmDetails = { message, details -> shown = message to details; false },
        )
        val result = tool.execute(ctx, args("body" to "x".repeat(5_000), "recipients" to "ende@example.com"))
        assertTrue(result.isError)
        val (message, details) = shown!!
        assertTrue(message, message.contains("body, recipients"))
        assertTrue(details.contains("x".repeat(5_000)) && details.contains("ende@example.com"))
        com.intellij.openapi.application.invokeAndWaitIfNeeded {
            val dialog = oo.assistant.ui.ToolConfirmDialog(project, message, details)
            try {
                assertEquals(details, dialog.detailsArea.text)
            } finally {
                dialog.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE)
            }
        }
    }

    /** Die IDE benennt überschriebene Methoden mit um – auch deren Dateien müssen geprüft und im Review sein. */
    fun testRenameTracksFilesOfOverriddenMembers() = runBlocking {
        renameFixture("src")
        val result = rename()
        assertFalse(result.text, result.isError)
        val tracker = ChangeTracker.get(project)
        for (rel in listOf("src/Payable.php", "src/Order.php", "src/Shop.php")) {
            assertTrue(rel, docText(rel).contains("settle("))
            assertTrue(result.text, result.text.contains(rel))
            assertNotNull(rel, tracker.snapshot(rel))
        }
        tracker.rejectAll()
        for (rel in listOf("src/Payable.php", "src/Order.php", "src/Shop.php")) {
            assertFalse(rel, docText(rel).contains("settle("))
            assertTrue(rel, docText(rel).contains("pay("))
        }
    }

    fun testRenameIsRejectedCompletelyWhenAnOverriddenMemberIsProtected() = runBlocking {
        renameFixture("vendor")
        val result = rename()
        assertTrue(result.text, result.isError)
        assertTrue(result.text, result.text.contains("vendor/Payable.php"))
        assertRenameLeftNothingBehind("vendor")
    }

    fun testRenameIsRejectedCompletelyOutsideTheWriteScope() = runBlocking {
        renameFixture("lib")
        val scope = oo.assistant.sandbox.WriteScope(listOf("src/"))
        val result = rename(scope)
        assertTrue(result.text, result.isError)
        assertTrue(result.text, result.text.contains("außerhalb deines Schreibbereichs"))
        assertRenameLeftNothingBehind("lib")
    }

    private fun assertRenameLeftNothingBehind(interfaceDir: String) {
        for (rel in listOf("$interfaceDir/Payable.php", "src/Order.php", "src/Shop.php")) {
            assertFalse(rel, docText(rel).contains("settle("))
            assertNull(rel, ChangeTracker.get(project).snapshot(rel))
        }
    }

    private fun renameFixture(interfaceDir: String) {
        write("$interfaceDir/Payable.php", "<?php\n\nnamespace App;\n\ninterface Payable\n{\n    public function pay(): void;\n}\n")
        write("src/Order.php", "<?php\n\nnamespace App;\n\nclass Order implements Payable\n{\n    public function pay(): void {}\n}\n")
        write("src/Shop.php", "<?php\n\nnamespace App;\n\nfunction checkout(Payable \$p): void\n{\n    \$p->pay();\n}\n")
        com.intellij.openapi.project.DumbService.getInstance(project).waitForSmartMode()
    }

    /** `Order::pay` → `settle`. */
    private suspend fun rename(scope: oo.assistant.sandbox.WriteScope? = null): oo.assistant.tools.ToolResult {
        val base = ctx()
        val ctx = ToolContext(
            base.project, base.sandbox, base.changes, 1, "t", base.settings, base.readCache, base.callNumber, base.confirm, writeScope = scope,
        )
        return oo.assistant.tools.write.RenameSymbolTool().execute(
            ctx, args("path" to "src/Order.php", "line" to 7, "symbol" to "pay", "new_name" to "settle"),
        )
    }

    private fun docText(rel: String): String = com.intellij.openapi.application.runReadActionBlocking {
        FileDocumentManager.getInstance().getDocument(root.findFileByRelativePath(rel)!!)!!.text
    }

    private fun bigPhpClass(): String = buildString {
        append("<?php\n\nnamespace App;\n\nclass Invoice\n{\n")
        for (i in 1..120) {
            append("    /**\n     * Methode $i\n     */\n")
            append("    public function method$i(): int\n    {\n        return $i;\n    }\n\n")
        }
        append("}\n")
    }
}
