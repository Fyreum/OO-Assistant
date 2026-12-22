package oo.assistant.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.UIUtil
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Role
import oo.assistant.llm.ThinkingPhase
import oo.assistant.llm.ToolCall
import oo.assistant.tools.ToolResult
import java.awt.Dimension
import java.awt.Point
import javax.swing.JPanel

/** Verhalten der Chat-Ansichten, das die Performance großer Chats betrifft. */
class ChatViewsTest : BasePlatformTestCase() {

    /** Text ändern darf den Chat nicht zur geänderten Nachricht scrollen (Caret von DefaultCaret). */
    fun testSetHtmlDoesNotScrollTheChat() {
        val spacer = { JPanel().apply { preferredSize = Dimension(300, 1000) } }
        val pane = WrappingHtmlPane().apply { setHtml(MarkdownHtml.toHtml("Erster Stand")) }
        val content = ScrollablePanel(StackLayout()).apply {
            add(spacer())
            add(pane)
            add(spacer())
        }
        val scroll = JBScrollPane(content).apply { setSize(300, 200) }
        // Nicht angezeigt: validate() legt nichts aus – daher von Hand
        repeat(3) {
            scroll.doLayout()
            scroll.viewport.doLayout()
            content.doLayout()
            UIUtil.dispatchAllInvocationEvents()
        }
        assertTrue(pane.height > 0)
        scroll.viewport.viewPosition = Point(0, 0)
        repeat(5) { i ->
            pane.setHtml(MarkdownHtml.toHtml("Neuer Stand $i\n\nmit mehr Text"))
            UIUtil.dispatchAllInvocationEvents()
        }
        assertEquals(0, scroll.viewport.viewPosition.y)
    }

    /** Gedankengang: während des Streams mit Shimmer, danach ruhig, aufklappbar; Antwort ohne Text bleibt sichtbar. */
    fun testThinkingSectionInAssistantMessage() {
        val view = AssistantMessageView(project)
        assertFalse(view.isVisible)
        view.setReasoning("Erst die Datei lesen", ThinkingPhase.RUNNING)
        assertTrue(view.isVisible)
        val thinking = UIUtil.findComponentOfType(view, ThinkingView::class.java)!!
        assertTrue(thinking.isThinking)
        view.setMarkdown("Antwort")
        assertFalse(thinking.isThinking)

        val toolOnly = oo.assistant.chat.ChatMessage(
            oo.assistant.chat.Role.ASSISTANT, content = "", reasoning = "Plan", reasoningMs = 2_500,
        )
        val other = AssistantMessageView(project)
        other.finish(toolOnly)
        assertTrue(other.isVisible)
        assertTrue(other.hasThinking)
        val section = UIUtil.findComponentOfType(other, ThinkingView::class.java)!!
        section.toggle()
        assertNotNull(UIUtil.findComponentOfType(section, WrappingHtmlPane::class.java))

        val plain = AssistantMessageView(project)
        plain.finish(oo.assistant.chat.ChatMessage(oo.assistant.chat.Role.ASSISTANT, content = "Nur Text"))
        assertFalse(plain.hasThinking)
        assertNull(UIUtil.findComponentOfType(plain, ThinkingView::class.java))
    }

    /** Erwartetes Nachdenken: sofort sichtbar, endet mit dem Tool-Aufruf und verschwindet ohne Gedankengang wieder. */
    fun testExpectedThinkingIsShownBeforeAnyText() {
        val view = AssistantMessageView(project)
        view.setReasoning("", ThinkingPhase.RUNNING)
        assertTrue(view.isVisible)
        val thinking = UIUtil.findComponentOfType(view, ThinkingView::class.java)!!
        assertTrue(thinking.isThinking)
        view.setReasoning("", ThinkingPhase.DONE)
        assertFalse(thinking.isThinking)
        assertTrue(view.hasThinking)
        view.setReasoning("", ThinkingPhase.NONE)
        assertFalse(view.isVisible)
        // Markierungen im Gedankengang bekommen keine Zeilen der Antwort
        assertNull(thinking.sourceText)
    }

    /** Tool-Aufrufe über mehrere Antworten ohne Text bleiben eine Karte; ihr Gedankengang wird darin zur Zeile. */
    fun testThinkingBetweenToolCallsStaysInOneGroup() {
        val view = TranscriptView(project, ToolPresenter(project))
        view.ensureBuilt()
        fun step(id: String, reasoning: String?) = view.add(
            ChatMessage(Role.ASSISTANT, content = "", reasoning = reasoning, reasoningMs = 1_000, toolCalls = listOf(ToolCall(id, "read_file", "{}"))),
            live = true,
        )
        step("a", "Erst lesen")
        step("b", "Dann weiter")
        view.streamStarted(thinkingExpected = true)
        step("c", null)
        // Gedankengang des ersten Schritts, danach eine Karte für alle Aufrufe
        assertEquals(2, view.componentCount)
        val group = view.getComponent(1) as ToolGroupView
        assertTrue(listOf("a", "b", "c").all { group.owns(it) })
        group.toggleExpanded()
        assertEquals(3, rows(group).size)
        assertEquals(1, UIUtil.findComponentsOfType(group, ThinkingView::class.java).size)
        // Neue Zeilen in der aufgeklappten Karte, vorhandene nicht doppelt
        step("d", "Und noch einer")
        group.toggleExpanded()
        group.toggleExpanded()
        assertEquals(4, rows(group).size)
        assertEquals(2, UIUtil.findComponentsOfType(group, ThinkingView::class.java).size)
    }

    fun testHtmlUsesSharedStyleSheet() {
        val a = WrappingHtmlPane().apply { setHtml(MarkdownHtml.toHtml("# Titel")) }
        val b = WrappingHtmlPane().apply { setHtml(MarkdownHtml.toHtml("Text")) }
        assertSame(ChatStyles.sheet(), ChatStyles.sheet())
        // Das Dokument enthält kein eigenes Stylesheet mehr, die Regeln kommen aus dem gemeinsamen
        assertFalse(MarkdownHtml.toHtml("Text").contains("<style"))
        val rule = (a.document as javax.swing.text.html.HTMLDocument).styleSheet.getRule("h1")
        assertNotNull(rule.getAttribute(javax.swing.text.html.CSS.Attribute.FONT_SIZE))
        assertNotSame(a.document, b.document)
    }

    /** Zeilen der Tool-Aufrufe entstehen erst beim Aufklappen, mit Ergebnis und Abbruch-Stand. */
    fun testToolGroupCreatesRowsWhenExpanded() {
        var described = 0
        val group = ToolGroupView()
        val icon = com.intellij.icons.AllIcons.Actions.Find
        group.add(ToolCall("a", "read_file", "{}")) { described++; "a.php" to icon }
        group.add(ToolCall("b", "search_text", "{}")) { described++; "foo" to icon }
        group.setResult("a", ToolResult("inhalt", summary = "3 Zeilen"))
        group.stopRunning()
        assertEquals(0, described)
        assertEquals(0, rows(group).size)

        group.toggleExpanded()
        assertEquals(2, described)
        val rows = rows(group)
        assertEquals(listOf(true, false), rows.map { it.hasResult })
        group.setResult("b", ToolResult("spät", isError = true))
        assertTrue(rows[1].isError)
    }

    /** Verläufe von Sub-Agenten werden erst beim Aufklappen aufgebaut – auch was live dazukam. */
    fun testTranscriptIsBuiltOnFirstExpand() {
        val view = TranscriptView(project, ToolPresenter(project))
        view.streamStarted()
        view.streamDelta("Zwischen")
        view.add(ChatMessage(Role.ASSISTANT, content = "Ich lese", toolCalls = listOf(ToolCall("c", "read_file", "{}"))), live = true)
        view.setToolResult("c", ToolResult("ok"))
        view.streamStarted()
        view.streamDelta("Bericht Teil 1")
        view.streamDelta("Bericht Teil 1 und 2")
        assertTrue(view.hasMessages)
        assertEquals(0, view.componentCount)

        view.ensureBuilt()
        view.flush()
        // Antwort, Tool-Gruppe, laufender Stream
        assertEquals(3, view.componentCount)
        val streaming = view.getComponent(2) as AssistantMessageView
        assertEquals("Bericht Teil 1 und 2", streaming.sourceText)
        assertTrue((view.getComponent(1) as ToolGroupView).let { g -> g.toggleExpanded(); rows(g).single().hasResult })
    }

    /** Live läuft ein einzelner Sub-Agent aufgeklappt, aus dem Verlauf geladen bleibt alles eingeklappt. */
    fun testLoadedSubagentsStartCollapsed() {
        val call = ToolCall("s", "run_subagents", """{"tasks":[{"title":"Analyse","kind":"investigate","instructions":"Prüfe X."}]}""")
        val live = SubagentsView(project, ToolPresenter(project), call)
        assertTrue(UIUtil.findComponentsOfType(live, SubagentRunView::class.java).single().expanded)

        val loaded = SubagentsView(project, ToolPresenter(project), call, collapsed = true)
        val run = UIUtil.findComponentsOfType(loaded, SubagentRunView::class.java).single()
        assertFalse(run.expanded)
        assertFalse(run.isShowingInParent(loaded))
        loaded.toggle()
        assertTrue(run.isShowingInParent(loaded))
        assertFalse(run.expanded)
    }

    private fun java.awt.Component.isShowingInParent(root: java.awt.Container): Boolean {
        var c: java.awt.Component? = this
        while (c != null && c !== root) { if (!c.isVisible) return false; c = c.parent }
        return c === root
    }

    private fun rows(c: java.awt.Container): List<ToolCallView> =
        c.components.flatMap { if (it is ToolCallView) listOf(it) else if (it is java.awt.Container) rows(it) else emptyList() }
}
