package oo.assistant.chat

import kotlinx.serialization.Serializable
import oo.assistant.llm.ReasoningEffort
import oo.assistant.llm.ThinkingBlock
import oo.assistant.llm.ToolCall
import oo.assistant.llm.Usage
import oo.assistant.tools.ToolAccess
import java.util.UUID

enum class ChatMode(val label: String, val allowed: Set<ToolAccess>) {
    ASK("Ask", setOf(ToolAccess.READ)),
    PLAN("Plan", setOf(ToolAccess.READ)),
    CODE("Code", setOf(ToolAccess.READ, ToolAccess.WRITE)),
    /** Gründliche Analyse: liest nur, verteilt Teilaufgaben an Sub-Agenten ([ToolAccess.DELEGATE]). */
    ANALYZE("Analyse", setOf(ToolAccess.READ, ToolAccess.DELEGATE)),
    /**
     * Koordiniert umsetzende Sub-Agenten (je mit eigenem Schreibbereich), prüft ihre Ergebnisse und räumt selbst auf:
     * liest, schreibt und delegiert.
     */
    ORCHESTRATE("Orchestrator", setOf(ToolAccess.READ, ToolAccess.WRITE, ToolAccess.DELEGATE)),
    ;

    override fun toString(): String = label
}

enum class Role { USER, ASSISTANT, TOOL, NOTICE }

@Serializable
data class AttachmentRef(
    val path: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val isDirectory: Boolean = false,
    /** Hash des Inhalts beim Senden – erkennt spätere Änderungen. */
    val contentHash: Int? = null,
    /** Nur Basis für Änderungserkennung, nicht in der UI anzeigen. */
    val hidden: Boolean = false,
    /** Vom Nutzer im Editor markierter Zeilenbereich (statt z. B. eines Symbols). */
    val selection: Boolean = false,
    /** Im Chat markierter Text; [path] ist dann leer, [startLine]/[endLine] beziehen sich auf die Nachricht. */
    val chat: ChatSnippet? = null,
    /** Kontext ohne Datei (lokale Änderungen, Regel); [path] ist dann leer. */
    val special: SpecialContext? = null,
    /** Angehängtes Bild (Screenshot, Bilddatei); [path] ist dann leer. */
    val image: ImageRef? = null,
) {
    val isChatSnippet: Boolean get() = chat != null && chat.origin == SnippetOrigin.CHAT

    /** Zeilenbereich als Text („16-20“ bzw. „16“), sonst `null`. */
    val lineRange: String?
        get() = startLine?.let { from -> if (endLine != null && endLine != from) "$from-$endLine" else "$from" }

    val label: String
        get() = when {
            special != null -> special.label
            image != null -> "Bild: " + image.label
            chat != null -> chat.origin.label + ": " + chat.title + (lineRange?.let { " $it" } ?: "")
            isDirectory && (path == "." || path.isEmpty()) -> "Projektstruktur"
            else -> path.substringAfterLast('/') + (lineRange?.let { ":$it" } ?: "")
        }

    /** Kurzform für Zusammenfassungen an das Modell (Pfad:Zeilen bzw. Art des Kontexts). */
    val summaryLabel: String
        get() = when {
            special != null -> when (special.kind) {
                SpecialKind.LOCAL_CHANGES -> "local changes"
                SpecialKind.RULE -> "rule ${special.name.orEmpty()}"
            }
            image != null -> "image " + image.label
            chat != null -> when (chat.origin) {
                SnippetOrigin.CHAT -> "chat selection"
                SnippetOrigin.CONSOLE -> "console output"
                SnippetOrigin.CODE_BLOCK -> "code block"
                SnippetOrigin.DIFF -> "changes: " + chat.title
            }
            else -> path + (lineRange?.let { ":$it" } ?: "")
        }

    /** Gleiche Quelle und gleicher Bereich (unabhängig von Hash und Sichtbarkeit). */
    fun sameTarget(other: AttachmentRef): Boolean =
        path == other.path && startLine == other.startLine && endLine == other.endLine && chat == other.chat && special == other.special &&
            image == other.image
}

/** Herkunft eines Textausschnitts ohne Datei. */
@Serializable
enum class SnippetOrigin(val label: String) {
    /** Im Chat markierter Text. */
    CHAT("Chat"),
    /** Ausgabe einer Run-/Debug-/Test-Konsole. */
    CONSOLE("Konsole"),
    /** Codeblock aus einer Antwort des Assistenten („Anwenden“). */
    CODE_BLOCK("Codeblock"),
    /** Diff aus der Versionsverwaltung (Commit-Auswahl, Commits aus dem Log, Branch gegen Basis). */
    DIFF("Änderungen"),
}

/** Textausschnitt ohne Datei; [title] = Chat-Titel bzw. Name der Konsole oder Sprache des Codeblocks. */
@Serializable
data class ChatSnippet(val title: String, val text: String, val origin: SnippetOrigin = SnippetOrigin.CHAT)

/**
 * Bild im Bildspeicher des Projekts ([ImageStore]); die Datei ist unveränderlich (Name = Hash des Inhalts),
 * damit eine einmal gesendete Nachricht bei jeder Anfrage identisch bleibt (Cache-Präfix).
 */
@Serializable
data class ImageRef(
    /** SHA-256 der gespeicherten Datei (Hex). */
    val id: String,
    val mime: String,
    val width: Int,
    val height: Int,
    /** Herkunft für die Anzeige (Dateiname bzw. „Zwischenablage“). */
    val name: String? = null,
) {
    val label: String get() = (name ?: "Bild") + " (" + width + "×" + height + ")"
}

@Serializable
enum class SpecialKind { LOCAL_CHANGES, RULE }

/** Kontext, der erst beim Senden ermittelt wird: lokale VCS-Änderungen bzw. eine Projektregel ([name]). */
@Serializable
data class SpecialContext(val kind: SpecialKind, val name: String? = null) {
    val label: String
        get() = when (kind) {
            SpecialKind.LOCAL_CHANGES -> "Lokale Änderungen"
            SpecialKind.RULE -> "Regel: ${name.orEmpty()}"
        }
}

@Serializable
data class ChatMessage(
    val role: Role,
    /** Exakt so an das Modell gesendeter Inhalt – nach dem Senden unveränderlich (Cache-Präfix). */
    val content: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    /** Nur UI: ursprünglicher Nutzertext ohne Kontextblock. */
    val display: String? = null,
    val attachments: List<AttachmentRef> = emptyList(),
    val mode: ChatMode? = null,
    val runId: Int? = null,
    val isError: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** Nur NOTICE: Grenze einer Kontext-Komprimierung (UI zeigt Marker + aufklappbare Zusammenfassung). */
    val compaction: Compaction? = null,
    /** Nur ASSISTANT: Thinking-Blöcke (Anthropic), werden in Tool-Schleifen unverändert zurückgeschickt. */
    val thinkingBlocks: List<ThinkingBlock> = emptyList(),
    /** Nur ASSISTANT, nur Anzeige: lesbarer Gedankengang des Modells – wird nie an das Modell gesendet. */
    val reasoning: String? = null,
    /** Nur ASSISTANT: Dauer des Nachdenkens (ms); gesetzt, sobald das Modell nachgedacht hat (auch ohne Text). */
    val reasoningMs: Long? = null,
    /** Nur NOTICE: Lauf wurde unterbrochen (Schrittlimit, abgeschnittene Antwort) – UI bietet „Weiter“ an. */
    val continueHint: Boolean = false,
    /** Nur TOOL von `run_subagents`: Verläufe der Sub-Agenten für die Anzeige – werden nie an das Modell gesendet. */
    val subagents: List<SubagentTranscript> = emptyList(),
) {
    val sentToModel: Boolean get() = role != Role.NOTICE

    /** Anzeige eines „Thinking“-Abschnitts (Gedankengang vorhanden bzw. Modell hat nachgedacht). */
    val hasThinking: Boolean get() = !reasoning.isNullOrBlank() || reasoningMs != null
}

/**
 * Verlauf eines Sub-Agenten für die Anzeige im Chat (eingerückt unter dem `run_subagents`-Aufruf).
 * [messages] enthält nur Antworten, Tool-Ergebnisse (gekürzt) und Hinweise, nicht den Auftrag.
 */
@Serializable
data class SubagentTranscript(
    val title: String,
    /** Anzeigename der Art („Untersuchung“, „Gegenprüfung“). */
    val kind: String,
    /** Endzustand („fertig“, „unvollständig“, „ohne Bericht“). */
    val state: String,
    val toolCalls: Int = 0,
    val durationMs: Long = 0,
    val messages: List<ChatMessage> = emptyList(),
    /** Nur Umsetzung: geänderte Dateien, z. B. „src/Cart.php (+3 −1)“. */
    val changedFiles: List<String> = emptyList(),
    /** Modell und Reasoning, z. B. „claude-sonnet-5-5 · Hoch“. */
    val detail: String? = null,
)

@Serializable
data class Compaction(
    /** Index der ersten Nachricht, die nach der Zusammenfassung wörtlich gesendet wird. */
    val keepFromIndex: Int,
    val summary: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** Geschätzter Kontext vor bzw. direkt nach der Komprimierung (Tokens). */
    val tokensBefore: Int = 0,
    val tokensAfter: Int = 0,
    /** Vom Nutzer ausgelöst (Button / `/compact`) statt automatisch. */
    val manual: Boolean = false,
    /** Laufende Nummer der Komprimierung in diesem Chat. */
    val number: Int = 1,
    val model: String? = null,
    /** Frühere Nutzernachrichten (wörtlich, chronologisch, budgetiert) – überleben jede Komprimierung. */
    val userMessages: List<String> = emptyList(),
    /** Bisher geänderte bzw. gelesene Dateien (aus den Tool-Aufrufen, deterministisch). */
    val changedFiles: List<String> = emptyList(),
    val readFiles: List<String> = emptyList(),
)

@Serializable
data class Conversation(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "Neuer Chat",
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    val messages: MutableList<ChatMessage> = mutableListOf(),
    var model: String = "",
    var mode: ChatMode = ChatMode.ASK,
    /** In der Chat-Leiste gewählter Reasoning-Aufwand ([ReasoningEffort.DEFAULT] = Vorgabe des Modells). */
    var reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    /** Beim Chat-Start eingefroren (Regeln + Projektkontext) für stabilen Cache-Präfix. */
    var frozenContext: String? = null,
    var frozenRulesHash: Int? = null,
    var compaction: Compaction? = null,
    var usage: Usage = Usage(),
    var lastPromptTokens: Int = 0,
    /** Anzahl Nachrichten zum Zeitpunkt von [lastPromptTokens] – spätere Nachrichten werden geschätzt. */
    var lastPromptMessageCount: Int = 0,
    var runCounter: Int = 0,
    var titleGenerated: Boolean = false,
)

@Serializable
data class ConversationSummary(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messageCount: Int,
)
