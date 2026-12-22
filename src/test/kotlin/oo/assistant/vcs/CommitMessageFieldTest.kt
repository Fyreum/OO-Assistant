package oo.assistant.vcs

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Der selbst getippte Text im Commit-Feld geht nur verloren, wenn die Erzeugung gelingt. */
class CommitMessageFieldTest : BasePlatformTestCase() {
    private val document by lazy { EditorFactory.getInstance().createDocument("ABC-1: mein Text") }

    fun testFailureRestoresTheTypedMessage() {
        val field = CommitMessageField(project, document)
        field.show("")
        assertEquals("ABC-1: mein Text", document.text)
        field.show("feat")
        field.show("feat: halb")
        assertEquals("feat: halb", document.text)
        field.restore()
        assertEquals("ABC-1: mein Text", document.text)
        // Noch eingereihte Aktualisierung des Streams
        field.show("feat: halb fertig")
        assertEquals("ABC-1: mein Text", document.text)
    }

    fun testFailureBeforeTheFirstTextKeepsLaterEdits() {
        val field = CommitMessageField(project, document)
        WriteAction.run<Exception> { com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { document.setText("weiter getippt") } }
        field.restore()
        assertEquals("weiter getippt", document.text)
    }

    fun testSuccessReplacesTheMessage() {
        val field = CommitMessageField(project, document)
        field.show("feat")
        field.finish("feat: fertig")
        field.show("feat: fer")
        field.restore()
        assertEquals("feat: fertig", document.text)
    }
}
