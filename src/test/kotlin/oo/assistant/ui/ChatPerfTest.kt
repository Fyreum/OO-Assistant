package oo.assistant.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.UIUtil
import oo.assistant.agent.AgentEvent
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.ChatMode
import oo.assistant.chat.ChatService
import oo.assistant.chat.Role
import oo.assistant.chat.SubagentTranscript
import oo.assistant.llm.ToolCall
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.image.BufferedImage
import javax.swing.JFrame

/**
 * Messwerte für einen großen Analyse-Chat (mehrere Runden mit Sub-Agenten, langen Berichten und Code-Blöcken):
 * Aufbau, Layout, Nachladen älterer Runden, Aufklappen aller Sub-Agenten, Scrollen, Live-Stream eines Sub-Agenten.
 * Läuft nur mit Umgebungsvariable OO_PERF=1 (mit OO_UI_PREVIEW=1 für echte Editor-Peers), Ausgabe mit Präfix „PERF“.
 */
class ChatPerfTest : HeavyPlatformTestCase() {

    fun testLargeAnalysisChat() {
        if (System.getenv("OO_PERF") == null) return
        fillConversation()
        val disposable = Disposer.newDisposable()
        try {
            val width = 700
            val height = 1000
            val heapBefore = usedHeap()
            var t = System.nanoTime()
            val panel = ChatPanel(project, disposable)
            report("ChatPanel()", t)
            val frame = if (!GraphicsEnvironment.isHeadless()) JFrame().apply {
                isUndecorated = true
                contentPane.add(panel)
                setSize(width, height)
                addNotify()
            } else null
            panel.setSize(width, height)
            t = System.nanoTime()
            repeat(2) { panel.validate(); UIUtil.dispatchAllInvocationEvents() }
            report("first validate", t)

            val scroll = findAll(panel, JBScrollPane::class.java).first { it.viewport.view is ScrollablePanel }
            val messages = scroll.viewport.view as ScrollablePanel
            println("PERF opened: components=${count(messages)} height=${messages.height} heap=${(usedHeap() - heapBefore) / 1_000_000} MB")

            t = System.nanoTime()
            var loads = 0
            // Ältere Runden laden automatisch, sobald ganz oben angekommen – bis nichts mehr hinzukommt
            var before = -1
            while (messages.componentCount != before && loads < 50) {
                before = messages.componentCount
                scroll.verticalScrollBar.value = 0
                repeat(3) { UIUtil.dispatchAllInvocationEvents() }
                loads++
            }
            report("load older rounds ($loads steps)", t)
            println("PERF all rounds: components=${count(messages)} height=${messages.height} heap=${(usedHeap() - heapBefore) / 1_000_000} MB")
            measureScroll("collapsed", scroll)

            t = System.nanoTime()
            // Aus dem Verlauf geladene Sub-Agenten sind eingeklappt
            findAll(messages, SubagentsView::class.java).forEach { it.toggle() }
            findAll(messages, SubagentRunView::class.java).forEach { if (!it.expanded) it.toggle() }
            findAll(messages, ToolGroupView::class.java).forEach { it.toggleExpanded() }
            panel.validate(); UIUtil.dispatchAllInvocationEvents()
            report("expand all subagents and tool groups", t)
            println("PERF expanded: components=${count(messages)} height=${messages.height} heap=${(usedHeap() - heapBefore) / 1_000_000} MB")
            measureScroll("expanded", scroll)

            val group = findAll(messages, ToolGroupView::class.java).last()
            t = System.nanoTime()
            repeat(20) {
                group.toggleExpanded()
                panel.validate()
            }
            report("20x toggle a tool group + validate", t)

            // Live: ein Sub-Agent streamt in seinen aufgeklappten Verlauf
            val subagents = findAll(messages, SubagentsView::class.java).last()
            val transcript = findAll(subagents, TranscriptView::class.java).first()
            subagents.onSubagentEvent(0, AgentEvent.StreamStarted())
            val text = report(10)
            t = System.nanoTime()
            repeat(100) { i ->
                subagents.onSubagentEvent(0, AgentEvent.StreamDelta(text.take(text.length * (i + 1) / 100)))
                transcript.flush()
                panel.validate()
            }
            report("100 subagent stream updates + validate", t)

            t = System.nanoTime()
            panel.setSize(width + 100, height)
            frame?.setSize(width + 100, height)
            panel.validate()
            report("resize width + validate", t)
            frame?.dispose()
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun fillConversation() {
        val conv = ChatService.get(project).current
        conv.title = "Perf"
        var id = 0
        fun nextId() = "c" + (id++)
        repeat(ROUNDS) { round ->
            conv.messages += ChatMessage(Role.USER, content = "Analysiere Bereich $round gründlich", mode = ChatMode.ANALYZE)
            val calls = (0 until 8).map { ToolCall(nextId(), "read_file", """{"path":"src/File$it.php"}""") }
            conv.messages += ChatMessage(Role.ASSISTANT, content = paragraph(round, 2), mode = ChatMode.ANALYZE, toolCalls = calls)
            calls.forEach { conv.messages += ChatMessage(Role.TOOL, content = toolOutput(3000), toolCallId = it.id, toolName = "read_file") }
            val subCall = ToolCall(nextId(), "run_subagents", """{"tasks":[${(0 until SUBAGENTS).joinToString(",") { """{"title":"Teil $it","kind":"investigate","instructions":"Prüfe Teil $it gründlich."}""" }}]}""")
            conv.messages += ChatMessage(Role.ASSISTANT, content = "", mode = ChatMode.ANALYZE, toolCalls = listOf(subCall))
            val transcripts = (0 until SUBAGENTS).map { s ->
                val msgs = ArrayList<ChatMessage>()
                repeat(SUB_STEPS) { step ->
                    val stepCalls = (0 until 3).map { ToolCall(nextId(), "search_text", """{"query":"q$step"}""") }
                    val code = if (step % 3 == 0) "\n\n```php\n" + code(12) + "\n```\n" else ""
                    msgs += ChatMessage(Role.ASSISTANT, content = paragraph(step, 1) + code, toolCalls = stepCalls, runId = 1)
                    stepCalls.forEach { msgs += ChatMessage(Role.TOOL, content = toolOutput(2000), toolCallId = it.id, toolName = "search_text", runId = 1) }
                }
                msgs += ChatMessage(Role.ASSISTANT, content = report(6), runId = 1)
                SubagentTranscript("Teil $s", "Untersuchung", "fertig", SUB_STEPS * 3, 60_000, msgs)
            }
            conv.messages += ChatMessage(Role.TOOL, content = "[#1] Reports", toolCallId = subCall.id, toolName = "run_subagents", subagents = transcripts)
            conv.messages += ChatMessage(Role.ASSISTANT, content = report(20), mode = ChatMode.ANALYZE)
        }
    }

    /** Zeichnet den sichtbaren Ausschnitt Schritt für Schritt über die ganze Höhe (wie Scrollen ohne Blitting). */
    private fun measureScroll(name: String, scroll: JBScrollPane) {
        val viewport = scroll.viewport
        val image = BufferedImage(viewport.width.coerceAtLeast(1), viewport.height.coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
        val max = (viewport.view.height - viewport.height).coerceAtLeast(0)
        val times = ArrayList<Double>()
        repeat(3) { paint(viewport, image) }
        var y = 0
        while (y <= max) {
            viewport.viewPosition = Point(0, y)
            UIUtil.dispatchAllInvocationEvents()
            val t = System.nanoTime()
            paint(viewport, image)
            times += (System.nanoTime() - t) / 1e6
            y += 120
        }
        times.sort()
        fun ms(v: Double) = "%.2f".format(v)
        println("PERF scroll[$name] frames=${times.size} avg=${ms(times.average())}ms p95=${ms(times[(times.size * 95) / 100])}ms max=${ms(times.last())}ms")
    }

    private fun paint(viewport: Component, image: BufferedImage) {
        val g = image.createGraphics()
        try {
            viewport.paint(g)
        } finally {
            g.dispose()
        }
    }

    private fun usedHeap(): Long {
        repeat(2) { System.gc() }
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun report(name: String, start: Long) = println("PERF $name: ${(System.nanoTime() - start) / 1_000_000} ms")

    private fun count(c: Component): Int = 1 + if (c is Container) c.components.sumOf { count(it) } else 0

    private fun <T> findAll(c: Component, type: Class<T>): List<T> {
        val result = mutableListOf<T>()
        if (type.isInstance(c)) result += type.cast(c)
        if (c is Container) c.components.forEach { result += findAll(it, type) }
        return result
    }

    private companion object {
        const val ROUNDS = 4
        const val SUBAGENTS = 6
        const val SUB_STEPS = 10

        fun paragraph(seed: Int, count: Int) = (0 until count).joinToString("\n\n") {
            "Ich prüfe jetzt **Abschnitt $seed.$it** und sehe mir `src/Checkout/Service$it.php` an. Dabei geht es um die " +
                "Berechnung der Preise, Rabatte und Versandkosten sowie die Frage, ob der Server alle Werte selbst berechnet."
        }

        fun code(lines: Int) = (0 until lines).joinToString("\n") { "    \$total += \$item->price() * \$item->quantity(); // Zeile $it" }

        fun toolOutput(chars: Int) = buildString { while (length < chars) append("line ").append(length).append(": some tool output text\n") }

        fun report(sections: Int) = buildString {
            append("# Bericht\n\n")
            repeat(sections) { i ->
                append("## Befund $i\n\n")
                append(paragraph(i, 2)).append("\n\n")
                append("- **Ort:** `src/Checkout/Cart.php:$i`\n- **Szenario:** Gutschein wird mehrfach eingelöst\n- **Empfehlung:** Idempotenz prüfen\n\n")
                if (i % 2 == 0) append("| Spalte | Wert |\n|---|---|\n| a | 1 |\n| b | 2 |\n\n")
                if (i % 3 == 0) append("```php\n").append(code(8)).append("\n```\n\n")
            }
        }
    }
}
