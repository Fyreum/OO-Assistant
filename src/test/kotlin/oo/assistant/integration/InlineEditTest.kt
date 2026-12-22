package oo.assistant.integration

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import oo.assistant.chat.ChatService
import oo.assistant.chat.InlineEditPrompt
import oo.assistant.settings.CredentialsStore
import oo.assistant.settings.LiteLlmConnection
import oo.assistant.ui.InlineEditService
import oo.assistant.ui.InlineEditSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Inline-Bearbeitung, während der Nutzer im selben Dokument weitertippt. */
class InlineEditTest : HeavyPlatformTestCase() {
    private val requested = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private var answer = ""
    private val server = FakeLlmServer { _, _ ->
        requested.countDown()
        release.await(30, TimeUnit.SECONDS)
        FakeLlmServer.answer(answer)
    }

    override fun runInDispatchThread(): Boolean = false

    override fun tearDown() {
        try {
            release.countDown()
            CredentialsStore.save(LiteLlmConnection("", ""))
            server.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testReplacementFollowsTextTypedAbove() =
        check(InlineEditPrompt.Mode.REPLACE, "ZWEI", type = { insertString(0, "neu\n") }, expected = "neu\neins\nZWEI\ndrei\n")

    fun testInsertionFollowsTextTypedAbove() =
        check(InlineEditPrompt.Mode.INSERT_AFTER, "NEU", type = { insertString(0, "neu\n") }, expected = "neu\neins\nzwei\nNEU\ndrei\n")

    fun testInsertionGoesBehindTextTypedOnTheSameLine() =
        check(InlineEditPrompt.Mode.INSERT_AFTER, "NEU", type = { insertString("eins\nzwei".length, " mehr") }, expected = "eins\nzwei mehr\nNEU\ndrei\n")

    fun testChangedRegionIsLeftAlone() =
        check(InlineEditPrompt.Mode.REPLACE, "ZWEI", type = { replaceString(5, 6, "Z") }, expected = "eins\nZwei\ndrei\n")

    /** Direkt neben dem Bereich getippt: Der Marker erfasst es nicht, der Vorschlag würde sonst damit verschmelzen. */
    fun testTextTypedNextToTheRegionIsNotMerged() =
        check(InlineEditPrompt.Mode.REPLACE, "ZWEI", type = { insertString("eins\nzwei".length, " mehr") }, expected = "eins\nzwei mehr\ndrei\n")

    /** Bearbeitet Zeile 2 von `eins/zwei/drei`; [type] läuft, während das Modell noch schreibt. */
    private fun check(mode: InlineEditPrompt.Mode, code: String, type: Document.() -> Unit, expected: String): Unit = runBlocking {
        answer = "```\n$code\n```"
        CredentialsStore.save(server.connection)
        val path = Path.of(project.basePath!!, "a.txt")
        Files.createDirectories(path.parent)
        Files.writeString(path, "eins\nzwei\ndrei\n")
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)!!
        var editor: Editor? = null
        try {
            val session = withContext(Dispatchers.EDT) {
                ChatService.get(project).setModel("test-model")
                val document = FileDocumentManager.getInstance().getDocument(file)!!
                editor = EditorFactory.getInstance().createEditor(document, project)
                val end = document.getLineEndOffset(1)
                val start = if (mode == InlineEditPrompt.Mode.INSERT_AFTER) end else document.getLineStartOffset(1)
                InlineEditSession(project, InlineEditService.get(project), editor!!, file, "a.txt", InlineEditSession.Region(start, end, mode))
                    .also { it.generate("ändern") }
            }
            assertTrue(requested.await(30, TimeUnit.SECONDS))
            withContext(Dispatchers.EDT) { WriteCommandAction.runWriteCommandAction(project) { session.document.type() } }
            release.countDown()
            withTimeout(30_000) { while (session.isGenerating) delay(10) }
            withContext(Dispatchers.EDT) {
                assertEquals(expected, session.document.text)
                com.intellij.openapi.util.Disposer.dispose(session)
            }
        } finally {
            withContext(Dispatchers.EDT) { editor?.let { EditorFactory.getInstance().releaseEditor(it) } }
        }
    }
}
