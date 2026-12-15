package oo.assistant.ui

import com.intellij.ide.ui.LafManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import com.intellij.util.ui.UIUtil
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.Role
import oo.assistant.llm.ToolCall
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JFrame

/**
 * Rendert das Chat-Fenster in PNG-Dateien (build/ui-preview) zur visuellen Kontrolle.
 * Läuft nur mit Umgebungsvariable OO_UI_PREVIEW=1.
 */
class ChatPreviewTest : HeavyPlatformTestCase() {

    fun testRenderPreview() {
        if (System.getenv("OO_UI_PREVIEW") == null) return
        com.intellij.openapi.util.IconLoader.activate()
        runCatching {
            com.intellij.ui.IconManager.deactivate()
            com.intellij.ui.IconManager.activate(com.intellij.ui.icons.CoreIconManager())
        }.onFailure { println("icon manager: $it") }
        val base = Path.of(project.basePath!!)
        Files.createDirectories(base)
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
        WriteAction.runAndWait<Exception> {
            PsiTestUtil.addContentRoot(module, root)
            val src = VfsUtil.createDirectoryIfMissing(root, "src")!!
            VfsUtil.saveText(src.createChildData(this, "InvoiceService.php"), "<?php\nnamespace App;\nclass InvoiceService {}\n")
            VfsUtil.saveText(root.createChildData(this, "PLAN.md"), "# Plan\n")
            VfsUtil.saveText(root.createChildData(this, "composer.json"), "{}\n")
        }

        val conv = ChatService.get(project).current
        conv.title = "OO Assistant: Projektzusammenfassung"
        conv.messages += ChatMessage(role = Role.USER, content = "fasse die wichtigsten punkte des projekts zusammen", mode = ChatMode.PLAN,
            attachments = listOf(AttachmentRef("src/InvoiceService.php"), AttachmentRef("PLAN.md", 10, 40), AttachmentRef("src", isDirectory = true),
                AttachmentRef("src/InvoiceService.php", 2, 3, selection = true),
                AttachmentRef("", 16, 20, chat = oo.assistant.chat.ChatSnippet("Pixelwerte in CSS umrechnen", "val width = 120"))))
        conv.messages += ChatMessage(role = Role.ASSISTANT, content = "", mode = ChatMode.PLAN, toolCalls = listOf(
            ToolCall("c1", "read_file", """{"path":"PLAN.md"}"""), ToolCall("c2", "list_directory", """{"path":"src"}""")))
        conv.messages += ChatMessage(role = Role.TOOL, content = "# Plan …", toolCallId = "c1", toolName = "read_file")
        conv.messages += ChatMessage(role = Role.TOOL, content = "InvoiceService.php", toolCallId = "c2", toolName = "list_directory")
        conv.messages += ChatMessage(role = Role.ASSISTANT, content = "", mode = ChatMode.PLAN, toolCalls = listOf(
            ToolCall("c3", "search_text", """{"query":"Invoice"}"""), ToolCall("c4", "read_file", """{"path":"composer.json"}""")))
        conv.messages += ChatMessage(role = Role.TOOL, content = "3 Treffer", toolCallId = "c3", toolName = "search_text")
        conv.messages += ChatMessage(role = Role.TOOL, content = "Datei nicht gefunden", toolCallId = "c4", toolName = "read_file", isError = true)
        conv.messages += ChatMessage(role = Role.ASSISTANT, content = "", mode = ChatMode.PLAN, toolCalls = listOf(
            ToolCall("c5", "ask_user", QUESTIONS)))
        conv.messages += ChatMessage(role = Role.TOOL, toolCallId = "c5", toolName = "ask_user", content = "[#5] " + oo.assistant.chat.UserQuestions.format(
            oo.assistant.chat.UserQuestions.parse(kotlinx.serialization.json.Json.parseToJsonElement(QUESTIONS) as kotlinx.serialization.json.JsonObject),
            oo.assistant.chat.QuestionResponse.Answered(listOf(
                oo.assistant.chat.QuestionAnswer(listOf("Architektur")),
                oo.assistant.chat.QuestionAnswer(listOf("Kurz"), "mit Beispielen")))))
        conv.messages += ChatMessage(role = Role.ASSISTANT, mode = ChatMode.PLAN, content = """
            Hier die wichtigsten Punkte:

            ### Architektur (`PLAN.md`)

            - **Pakete** unter `src/main/kotlin/oo/assistant/`: `settings`, `sandbox`, `llm`
            - **Zentrale Komponenten:** `AgentRunner`, `ToolRegistry`, `LiteLlmClient` (SSE)
            - **Technik:** Swing statt Compose/Jewel, siehe `src/InvoiceService.php:3`

            ### Verteilung & Betrieb

            1. Kein Marketplace: ZIP-Installation oder Custom Plugin Repository
            2. Bau mit Gradle, Ergebnis in `build/distributions/`

            ```php
            final class InvoiceService
            {
                public function approve(Invoice ${'$'}invoice): void {}
            }
            ```

            Soll ich einzelne Bereiche vertiefen?
        """.trimIndent())
        conv.messages += ChatMessage(role = Role.NOTICE, content = "Lauf abgebrochen.")

        oo.assistant.settings.AssistantSettings.get().chatModel = "claude-sonnet-4-5-20250929"
        ChatService.get(project).addAttachment(AttachmentRef("src/InvoiceService.php"))
        ChatService.get(project).addAttachment(AttachmentRef("PLAN.md"))
        runCatching {
            for (name in listOf("PLAN.md", "src/InvoiceService.php", "composer.json")) {
                com.intellij.openapi.fileEditor.OpenFileDescriptor(project, root.findFileByRelativePath(name)!!).navigate(true)
            }
        }.onFailure { println("open editor failed: $it") }
        // Markierung in einem Editor: erscheint als „Auswahl“-Chip in der Eingabe
        val selectionDoc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(root.findFileByRelativePath("src/InvoiceService.php")!!)!!
        val selectionEditor = com.intellij.openapi.editor.EditorFactory.getInstance().createEditor(selectionDoc, project, com.intellij.openapi.editor.EditorKind.MAIN_EDITOR)
        Disposer.register(testRootDisposable) { com.intellij.openapi.editor.EditorFactory.getInstance().releaseEditor(selectionEditor) }
        selectionEditor.selectionModel.setSelection(selectionDoc.getLineStartOffset(1), selectionDoc.getLineStartOffset(2))
        val out = Path.of(System.getProperty("user.dir"), "build", "ui-preview")
        Files.createDirectories(out)
        println("headless=" + GraphicsEnvironment.isHeadless())
        if (switchTheme(dark = false)) {
            render(out.resolve("chat-light.png"), expand = false)
            render(out.resolve("chat-light-expanded.png"), expand = true)
            render(out.resolve("question-light.png"), expand = false, question = true)
        }
        if (switchTheme(dark = true)) {
            render(out.resolve("chat-dark.png"), expand = false)
            render(out.resolve("chat-dark-expanded.png"), expand = true)
            render(out.resolve("question-dark.png"), expand = false, question = true)
            renderComponent(out.resolve("attach-menu-dark.png")) { AttachMenu(project, {}, {}, {}).buildPanel() }
            for ((name, state) in PREVIEW_QUOTAS) {
                renderComponent(out.resolve("quota-$name-dark.png")) { QuotaButton().apply { showForPreview(state) }.createPopupContent() }
            }
            render(out.resolve("chat-dark-narrow.png"), expand = false, width = 300)
        }
        if (switchTheme(dark = true)) {
            renderSubagents(out.resolve("subagents-dark.png"))
            renderMarkdown(out.resolve("markdown-dark.png"))
            renderWelcome(out.resolve("welcome-dark.png"), configured = true)
            renderWelcome(out.resolve("welcome-setup-dark.png"), configured = false)
            renderWelcome(out.resolve("welcome-narrow-dark.png"), configured = true, width = 300)
        }
        if (switchTheme(dark = false)) {
            renderSubagents(out.resolve("subagents-light.png"))
            renderMarkdown(out.resolve("markdown-light.png"))
            renderWelcome(out.resolve("welcome-light.png"), configured = true)
            renderComponent(out.resolve("quota-normal-light.png")) { QuotaButton().apply { showForPreview(PREVIEW_QUOTAS.first().second) }.createPopupContent() }
        }
    }

    private fun switchTheme(dark: Boolean): Boolean = try {
        val laf = LafManager.getInstance()
        val theme = laf.installedThemes.firstOrNull { it.isDark == dark && it.name.contains(if (dark) "Dark" else "Light") }
            ?: laf.installedThemes.firstOrNull { it.isDark == dark } ?: return false
        laf.setCurrentLookAndFeel(theme, true)
        laf.updateUI()
        val scheme = EditorColorsManager.getInstance().getScheme(if (dark) "Darcula" else "Default")
        if (scheme != null) EditorColorsManager.getInstance().setGlobalScheme(scheme)
        println("theme=" + theme.name)
        true
    } catch (e: Throwable) {
        println("theme switch failed: $e")
        false
    }

    private fun renderComponent(file: Path, create: () -> javax.swing.JComponent) {
        val panel = create()
        val size = panel.preferredSize
        val frame = JFrame().apply {
            isUndecorated = true
            contentPane.add(panel)
            setSize(size.width, size.height)
            addNotify()
        }
        panel.setSize(size.width, size.height)
        repeat(3) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val image = BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = com.intellij.util.ui.JBUI.CurrentTheme.Popup.BACKGROUND
        g.fillRect(0, 0, size.width, size.height)
        panel.paint(g)
        g.dispose()
        ImageIO.write(image, "png", file.toFile())
        frame.dispose()
        println("wrote $file")
    }

    /** Startansicht eines leeren Chats. */
    private fun renderWelcome(file: Path, configured: Boolean, width: Int = 480) {
        val view = WelcomeView(project.name, ChatMode.PLAN, configured, {}, {}, {})
        val panel = javax.swing.JPanel(StackLayout()).apply {
            background = ChatTheme.background
            border = com.intellij.util.ui.JBUI.Borders.empty(ChatTheme.OUTER)
            add(view)
            setSize(width, 2000)
        }
        repeat(3) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val height = panel.preferredSize.height
        panel.setSize(width, height)
        repeat(2) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        panel.paint(g)
        g.dispose()
        ImageIO.write(image, "png", file.toFile())
        println("wrote $file")
    }

    /** `run_subagents` mit gespeicherten Verläufen: zwei Sub-Agenten aufgeklappt, einer eingeklappt. */
    private fun renderSubagents(file: Path, width: Int = 560) {
        val call = ToolCall("s1", "run_subagents", """{"tasks":[
            {"title":"Preisberechnung","kind":"implement","instructions":"Runde erst nach der Summierung.","focus":"src/InvoiceService.php:2","write_scope":["src/InvoiceService.php","tests/"],"model":"sonnet","reasoning_effort":"high"},
            {"title":"Webhook-Signatur","kind":"verify","instructions":"Versuche den Befund zur fehlenden Signaturprüfung zu widerlegen."},
            {"title":"Tests","kind":"investigate","instructions":"Welche Tests decken die Rechnung ab?"}]}""")
        fun transcript(title: String, kind: String, report: String, changed: List<String> = emptyList(), detail: String? = null) =
            oo.assistant.chat.SubagentTranscript(title, kind, "fertig", 3, 42_000, changedFiles = changed, detail = detail, messages = listOf(
            ChatMessage(Role.ASSISTANT, content = "Ich sehe mir zuerst die Klasse an.", runId = 1, toolCalls = listOf(
                ToolCall("a1", "read_file", """{"path":"src/InvoiceService.php"}"""), ToolCall("a2", "search_text", """{"query":"calculateTotal"}"""))),
            ChatMessage(Role.TOOL, content = "<?php …", toolCallId = "a1", toolName = "read_file", runId = 1),
            ChatMessage(Role.TOOL, content = "2 Treffer", toolCallId = "a2", toolName = "search_text", runId = 1),
            ChatMessage(Role.ASSISTANT, content = "", runId = 1, toolCalls = listOf(ToolCall("a3", "find_usages", """{"symbol":"calculateTotal"}"""))),
            ChatMessage(Role.TOOL, content = "1 Verwendung", toolCallId = "a3", toolName = "find_usages", runId = 1),
            ChatMessage(Role.ASSISTANT, content = report, runId = 1),
        ))
        val view = SubagentsView(project, ToolPresenter(project), call)
        view.setResult(oo.assistant.tools.ToolResult("[#1] Reports of 3 subagent(s).", summary = "3 Berichte · 1 min 4 s"), listOf(
            transcript("Preisberechnung", "Umsetzung", "## Ergebnis\nUmgesetzt.\n## Offene Punkte\nKeine.",
                listOf("src/InvoiceService.php (+4 −2)", "tests/InvoiceServiceTest.php (neu)"), "claude-sonnet-5-5 · Hoch"),
            transcript("Webhook-Signatur", "Gegenprüfung", "**Urteil:** bestätigt – die Signatur wird nicht geprüft."),
            transcript("Tests", "Untersuchung", "Keine Tests gefunden."),
        ))
        view.stopRunning()
        val panel = javax.swing.JPanel(StackLayout()).apply {
            background = ChatTheme.background
            border = com.intellij.util.ui.JBUI.Borders.empty(ChatTheme.OUTER)
            add(view)
            setSize(width, 2000)
        }
        repeat(2) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        findAll(view, SubagentRunView::class.java).take(2).forEach { it.toggle() }
        findAll(view, ToolGroupView::class.java).first().toggleExpanded()
        repeat(3) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val height = panel.preferredSize.height
        panel.setSize(width, height)
        repeat(2) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        panel.paint(g)
        g.dispose()
        ImageIO.write(image, "png", file.toFile())
        println("wrote $file")
    }

    /** Alle Markdown-Elemente in einer HTML-Ansicht (Stylesheet-Kontrolle). */
    private fun renderMarkdown(file: Path, width: Int = 560) {
        println(MarkdownHtml.body(MARKDOWN_SAMPLE))
        val pane = WrappingHtmlPane().apply { setHtml(MarkdownHtml.toHtml(MARKDOWN_SAMPLE)) }
        val panel = javax.swing.JPanel(StackLayout()).apply {
            background = ChatTheme.background
            border = com.intellij.util.ui.JBUI.Borders.empty(ChatTheme.OUTER)
            add(pane)
            setSize(width, 2000)
        }
        repeat(3) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
        val height = panel.preferredSize.height
        panel.setSize(width, height)
        layoutAll(panel)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        panel.paint(g)
        g.dispose()
        ImageIO.write(image, "png", file.toFile())
        println("wrote $file")
    }

    private fun render(file: Path, expand: Boolean, question: Boolean = false, width: Int = 560) {
        val disposable = Disposer.newDisposable()
        try {
            val panel = ChatPanel(project, disposable)
            val height = 1250
            val frame = if (!GraphicsEnvironment.isHeadless()) JFrame().apply {
                isUndecorated = true
                contentPane.add(panel)
                setSize(width, height)
                addNotify()
            } else null
            panel.setSize(width, height)
            repeat(3) {
                layoutAll(panel)
                UIUtil.dispatchAllInvocationEvents()
            }
            findAll(panel, QuotaButton::class.java).forEach { it.showForPreview(PREVIEW_QUOTAS.first().second); it.repaint() }
            findAll(panel, ComposerPanel::class.java).single().setChatSelection(
                AttachmentRef("", 16, 20, chat = oo.assistant.chat.ChatSnippet("OO Assistant: Projektzusammenfassung", "Pakete unter src/main")))
            findAll(panel, ComposerPanel::class.java).single().refreshChips()
            repeat(2) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
            if (question) {
                val pending = oo.assistant.chat.PendingQuestion("q", listOf(
                    oo.assistant.chat.UserQuestion("Wie soll es weitergehen?", "Weiter", listOf(
                        oo.assistant.chat.QuestionOption("Weiter wie besprochen (Empfohlen)", "Ich mache mit dem aktuellen Stand weiter."),
                        oo.assistant.chat.QuestionOption("Pausieren", "Ich stoppe hier und warte auf deine Anweisung."),
                        oo.assistant.chat.QuestionOption("Zusammenfassung", "Ich fasse den bisherigen Stand kurz zusammen."))),
                    oo.assistant.chat.UserQuestion("Welche Bereiche?", "Bereiche", listOf(
                        oo.assistant.chat.QuestionOption("A", "a"), oo.assistant.chat.QuestionOption("B", "b")), multiSelect = true)))
                findAll(panel, ComposerPanel::class.java).single().showQuestion(pending) {}
                if (file.toString().contains("dark")) findAll(panel, QuestionPanel::class.java).single().select(1)
                repeat(3) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
            }
            if (expand) {
                findAll(panel, ToolGroupView::class.java).forEach { it.toggleExpanded() }
                repeat(2) { layoutAll(panel); UIUtil.dispatchAllInvocationEvents() }
            }
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            panel.paint(g)
            g.dispose()
            ImageIO.write(image, "png", file.toFile())
            frame?.dispose()
            println("wrote $file")
        } finally {
            Disposer.dispose(disposable)
        }
    }

    companion object {
        private val PREVIEW_QUOTAS = listOf(
            "normal" to QuotaState.Loaded(oo.assistant.llm.KeyQuota(1.29, 3.0, java.time.Instant.now().plusSeconds(14 * 86400L + 3 * 3600 + 120), "30d", "dev-team"), java.time.Instant.now()),
            "low" to QuotaState.Loaded(oo.assistant.llm.KeyQuota(2.71, 3.0, java.time.Instant.now().plusSeconds(4 * 3600 + 180), "1mo"), java.time.Instant.now()),
            "unlimited" to QuotaState.Loaded(oo.assistant.llm.KeyQuota(12.34, null), java.time.Instant.now()),
            "error" to QuotaState.Failed("LiteLLM-Fehler 401 (API-Key prüfen): Authentication Error, Invalid proxy server token passed."),
        )
        private val MARKDOWN_SAMPLE = """
            # Projektübersicht

            Einleitung mit **fett**, *kursiv*, ~~durchgestrichen~~, `inline code`, einer Datei `src/Service/Invoice.php:42` und einem [Link](https://example.org).

            ## Struktur

            | Bereich | Dateien |
            |---|---|
            | `src/lib` (Kern-Code, Komponenten, Server) | ca. 1.083 (Rest nach Abzug der übrigen Bereiche) |
            | `src/routes` | 48 |
            | `prisma/` (Schema, 42 Migrationen) | 44 |
            | Root-Dateien (`package.json`, `README.md`) | 14 |

            ### Listen

            - Erster Punkt
            - Zweiter Punkt mit `code`
              - Verschachtelt
              - Noch einer
            - Dritter Punkt

            1. Schritt eins
            2. Schritt zwei
            3. Schritt drei

            - [x] Erledigt
            - [ ] Offen

            > Hinweis: Zitate sollten sich klar vom Fließtext absetzen,
            > auch über mehrere Zeilen.

            ---

            #### Kleine Überschrift

            Abschließender Absatz.
        """.trimIndent()
        private val QUESTIONS ="""{"questions":[
            {"question":"Welcher Bereich ist am wichtigsten?","header":"Fokus","multiSelect":false,"options":[
                {"label":"Architektur","description":"Aufbau und Komponenten"},{"label":"Betrieb","description":"Build und Verteilung"}]},
            {"question":"Wie ausführlich soll die Zusammenfassung sein?","header":"Umfang","multiSelect":false,"options":[
                {"label":"Kurz","description":"Stichpunkte"},{"label":"Ausführlich","description":"Mit Details"}]}]}"""
    }

    private fun layoutAll(c: Component) {
        if (c is Container) {
            c.doLayout()
            c.components.forEach { layoutAll(it) }
        }
    }

    private fun <T> findAll(c: Component, type: Class<T>): List<T> {
        val result = mutableListOf<T>()
        if (type.isInstance(c)) result += type.cast(c)
        if (c is Container) c.components.forEach { result += findAll(it, type) }
        return result
    }
}
