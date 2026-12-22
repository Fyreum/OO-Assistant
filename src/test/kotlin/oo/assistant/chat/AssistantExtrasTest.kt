package oo.assistant.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import oo.assistant.agent.PromptBuilder
import oo.assistant.git.BaseBranches
import oo.assistant.settings.CacheMode
import oo.assistant.vcs.CommitReviewResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Inline-Bearbeitung, Bilder, Commit-Prüfung und Basis-Branches (Punkte 8–11). */
class AssistantExtrasTest {

    // ------------------------------------------------------------------ Inline-Bearbeitung

    @Test
    fun `inline prompt marks the region and repeats it`() {
        val prompt = InlineEditPrompt.build(
            "src/A.php", "PHP", "<?php\n", "function a() {}", "\nfunction b() {}\n",
            InlineEditPrompt.Mode.REPLACE, "add return type",
        )
        assertTrue(prompt.contains("<?php\n${InlineEditPrompt.START}\nfunction a() {}\n${InlineEditPrompt.END}\nfunction b() {}"))
        assertTrue(prompt.contains("Region to change"))
        assertTrue(prompt.contains("Instruction: add return type"))
        assertTrue(prompt.contains("```php\n"))
    }

    @Test
    fun `inline prompt for insertion puts the marker on its own line`() {
        val insert = InlineEditPrompt.build("a.kt", "Kotlin", "val x = 1", "", "\nval y = 2", InlineEditPrompt.Mode.INSERT_AFTER, "log x")
        assertTrue(insert.contains("val x = 1\n${InlineEditPrompt.INSERT}\nval y = 2"))
        val fill = InlineEditPrompt.build("a.kt", "Kotlin", "a\n", "    ", "\nb", InlineEditPrompt.Mode.FILL, "x")
        assertTrue(fill.contains("a\n${InlineEditPrompt.INSERT}\nb"))
        assertFalse(fill.contains("Region to change"))
    }

    @Test
    fun `inline prompt shows only a window of large files and lists earlier instructions`() {
        val before = (1..3000).joinToString("\n") { "line $it" } + "\n"
        val prompt = InlineEditPrompt.build("big.txt", "Text", before, "target", "\nrest", InlineEditPrompt.Mode.REPLACE, "now", listOf("first"))
        assertTrue(prompt.contains("Excerpt around the region"))
        assertTrue(prompt.contains("lines above omitted"))
        assertFalse(prompt.contains("line 100\n"))
        assertTrue(prompt.contains("line 2999"))
        assertTrue(prompt.contains("- first"))
    }

    @Test
    fun `inline prompt fence is longer than backticks in the code`() {
        val prompt = InlineEditPrompt.build("README.md", "Markdown", "", "```kotlin\nx\n```", "", InlineEditPrompt.Mode.REPLACE, "y")
        assertTrue(prompt.contains("````md\n"))
    }

    @Test
    fun `extracts code from the first fenced block`() {
        assertEquals("a\n  b", InlineEditPrompt.extractCode("Hier:\n```php\na\n  b\n```\nFertig."))
        assertEquals("x", InlineEditPrompt.extractCode("x\n"))
        // Abgeschnitten (kein schließender Zaun) und Marker, die das Modell mitliefert
        assertEquals("a\nb", InlineEditPrompt.extractCode("```\n${InlineEditPrompt.START}\na\nb"))
        assertEquals("inner ``` text", InlineEditPrompt.extractCode("````\ninner ``` text\n````"))
        assertNull(InlineEditPrompt.extractCode("```\n```"))
    }

    // ------------------------------------------------------------------ Commit-Prüfung, Branches

    @Test
    fun `commit review answer OK means no findings`() {
        assertNull(CommitReviewResult.findings("OK"))
        assertNull(CommitReviewResult.findings("**OK**"))
        assertNull(CommitReviewResult.findings("OK – nichts Relevantes gefunden."))
        val findings = CommitReviewResult.findings("ISSUES\n- `a.php:3` – hoch – SQL-Injection\n- `b.php:9` – niedrig – var_dump")
        assertEquals("- `a.php:3` – hoch – SQL-Injection\n- `b.php:9` – niedrig – var_dump", findings)
        assertEquals(2, CommitReviewResult.count(findings!!))
        assertEquals("Freitext ohne Format", CommitReviewResult.findings("Freitext ohne Format"))
    }

    @Test
    fun `empty or truncated commit reviews are not a clean result`() {
        assertNull(CommitReviewResult.evaluate("OK", truncated = false))
        for ((answer, truncated) in listOf("" to false, " \n" to false, "" to true, "OK" to true, "ISSUES" to true)) {
            org.junit.Assert.assertThrows(answer, oo.assistant.llm.LlmException::class.java) { CommitReviewResult.evaluate(answer, truncated) }
        }
        val partial = CommitReviewResult.evaluate("ISSUES\n- `a.php:3` – hoch – SQL-Inj", truncated = true)!!
        assertTrue(partial, partial.startsWith("- `a.php:3`"))
        assertTrue(partial, partial.contains("möglicherweise unvollständig"))
        assertEquals(1, CommitReviewResult.count(partial))
    }

    @Test
    fun `base branch candidates prefer main branches and skip current`() {
        val candidates = BaseBranches.candidates(
            "feature/x",
            listOf("feature/x", "develop", "main"),
            listOf("origin/HEAD", "origin/main", "origin/feature/x", "origin/release"),
        )
        assertEquals(listOf("origin/main", "main", "develop"), candidates.take(3))
        assertFalse("feature/x" in candidates)
        assertFalse("origin/HEAD" in candidates)
        assertTrue("origin/release" in candidates)
    }

    // ------------------------------------------------------------------ Bilder und Diffs

    @Test
    fun `images are scaled to the provider limits but never enlarged`() {
        assertEquals(800 to 600, ImageStore.targetSize(800, 600))
        val (w, h) = ImageStore.targetSize(3840, 2160)
        assertTrue(w <= ImageStore.MAX_EDGE && h <= ImageStore.MAX_EDGE)
        assertTrue(w.toLong() * h <= 1_150_000)
        assertEquals(3840.0 / 2160, w.toDouble() / h, 0.01)
    }

    private val image = ImageRef("a".repeat(64), "image/png", 100, 50, "shot.png")

    private fun conversationWithImage() = Conversation(id = "c1").apply {
        messages += ChatMessage(Role.USER, content = "Was zeigt das Bild?", attachments = listOf(AttachmentRef("", image = image)))
    }

    private fun lastUserContent(body: JsonObject): JsonArray =
        body["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonArray

    @Test
    fun `user message with image is sent as image and text parts`() {
        val built = PromptBuilder(CacheMode.ANTHROPIC, false, images = { "data:image/png;base64,QUJD" }).build(conversationWithImage(), "m", JsonArray(emptyList()), 100, null)
        val parts = lastUserContent(built.body)
        assertEquals("image_url", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,QUJD", parts[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("Was zeigt das Bild?", parts[1].jsonObject["text"]!!.jsonPrimitive.content)
        // Cache-Breakpoint auf dem letzten Teil, damit das Bild zum gecachten Präfix gehört
        assertTrue(parts[1].jsonObject.containsKey("cache_control"))
    }

    @Test
    fun `images are replaced by a fixed note for models without vision or missing files`() {
        val noVision = PromptBuilder(CacheMode.NONE, false, images = null).build(conversationWithImage(), "m", JsonArray(emptyList()), 100, null)
        val text = lastUserContent(noVision.body).single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.endsWith("[1 attached image(s) omitted: the current model does not accept images]"))
        val missing = PromptBuilder(CacheMode.NONE, false, images = { null }).build(conversationWithImage(), "m", JsonArray(emptyList()), 100, null)
        assertTrue(lastUserContent(missing.body).single().jsonObject["text"]!!.jsonPrimitive.content.endsWith("no longer available]"))
    }

    @Test
    fun `image attachments survive serialization and count as tokens`() {
        val ref = AttachmentRef("", image = image)
        val json = Json { encodeDefaults = false }
        assertEquals(ref, json.decodeFromString(AttachmentRef.serializer(), json.encodeToString(AttachmentRef.serializer(), ref)))
        assertEquals("Bild: shot.png (100×50)", ref.label)
        assertFalse(ref.sameTarget(AttachmentRef("", image = image.copy(id = "b".repeat(64)))))
        assertTrue(oo.assistant.agent.ContextManager.estimateTokens(conversationWithImage().messages) > ImageStore.estimateTokens(image))
    }

    @Test
    fun `diff snippets are rendered with their own header and larger limit`() {
        val diff = "x".repeat(30_000)
        val ref = AttachmentRef("", chat = ChatSnippet("Branch a gegen main", diff, SnippetOrigin.DIFF))
        val rendered = ContextComposer.renderChatSnippet(ref, ref.chat!!)
        assertTrue(rendered.startsWith("--- version control changes: Branch a gegen main (attached by the user) ---\n"))
        assertTrue(rendered.contains(diff))
        assertTrue(rendered.endsWith("--- end of changes ---\n"))
        assertEquals("changes: Branch a gegen main", ref.summaryLabel)
    }

    @Test
    fun `vcs prompts are available as slash commands`() {
        val names = PromptLibrary.BUILTIN.map { it.name }
        assertTrue(names.containsAll(listOf("review-changes", "explain-commit", "pr-description")))
        assertTrue(PromptLibrary.BUILTIN.all { PromptLibrary.isValidName(it.name) })
        assertEquals(ChatMode.ASK, PromptLibrary.PR_DESCRIPTION.mode)
        assertTrue(JsonPrimitive(PromptLibrary.REVIEW_CHANGES.expand("nur Sicherheit")).content.endsWith("nur Sicherheit"))
    }
}
