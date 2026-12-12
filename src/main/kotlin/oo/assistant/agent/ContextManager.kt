package oo.assistant.agent

import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Compaction
import oo.assistant.chat.Conversation
import oo.assistant.chat.ImageStore
import oo.assistant.chat.Role
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.LlmException
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.StreamAccumulator
import oo.assistant.llm.Usage
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.CacheMode

/**
 * Kontextbudget und Komprimierung großer Chats.
 *
 * Angelehnt an die Agenten, die T3 Code ansteuert (Codex, Claude Code):
 * - Auslöser: Schwelle relativ zum *effektiven* Kontextfenster (Fenster minus Ausgabe-Reserve, mit Puffer),
 *   zusätzlich reaktiv, wenn der Provider einen Kontextüberlauf meldet.
 * - Ein kleines Modell (Einstellung „Kleines Modell“, z. B. Haiku) fasst den alten Teil strukturiert zusammen.
 * - Wörtlich erhalten bleiben: der laufende Turn (bzw. dessen jüngster Teil), frühere Nutzernachrichten bis
 *   zu einem Budget (Codex: 20k Tokens) und eine deterministische Liste gelesener/geänderter Dateien.
 * - Die Zusammenfassung wird als User-Nachricht mit festem Präfix vor den wörtlichen Rest gesetzt.
 *   Tool-Ergebnisse werden beim Entstehen begrenzt; komprimiert wird gebündelt und selten, damit danach
 *   wieder ein stabiler Cache-Präfix entsteht.
 */
object ContextManager {

    /** Max. Reserve für die Modellantwort innerhalb des Kontextfensters. */
    private const val MAX_OUTPUT_RESERVE = 20_000

    /** Abstand der Auto-Schwelle zum effektiven Fenster (Claude Code: ~13k). */
    private const val AUTO_COMPACT_BUFFER = 13_000

    /** Budget für wörtlich erhaltene frühere Nutzernachrichten (Codex: COMPACT_USER_MESSAGE_MAX_TOKENS). */
    private const val USER_MESSAGES_MAX_TOKENS = 20_000

    /** Wörtlich behaltener Verlauf am Ende (automatische Komprimierung). */
    private const val KEEP_TAIL_MAX_TOKENS = 40_000

    private const val SUMMARY_MAX_TOKENS = 8_000

    /** Nach so vielen Fehlschlägen in Folge keine automatische Komprimierung mehr im Lauf (Thrashing-Schutz). */
    const val MAX_CONSECUTIVE_FAILURES = 3

    private const val MAX_FILES = 40

    private val WRITE_TOOLS = setOf(
        "edit_file", "replace_symbol", "insert_code", "write_file", "delete_file", "move_file", "rename_symbol", "reformat_code",
    )

    // ------------------------------------------------------------------ Token-Schätzung

    fun estimateTokens(text: String?): Int = ((text?.length ?: 0) / 3.5).toInt() + 4

    fun estimateTokens(messages: List<ChatMessage>): Int = messages.filter { it.sentToModel }.sumOf { m ->
        estimateTokens(m.content) + m.toolCalls.sumOf { estimateTokens(it.arguments) + 10 } +
            m.attachments.sumOf { ref -> ref.image?.let { ImageStore.estimateTokens(it) } ?: 0 }
    }

    /** System-Prompt, eingefrorener Projektkontext und Tool-Definitionen. */
    fun overheadTokens(frozenContext: String?, tools: JsonArray): Int =
        estimateTokens(Prompts.SYSTEM) + estimateTokens(frozenContext) + estimateTokens(tools.toString())

    /** Kontextfenster eines Modells, wie es für die Komprimierung zählt. */
    data class Window(val maxInput: Int, val maxOutput: Int) {
        /** Fenster minus Platz für die Antwort. */
        val effective: Int = maxOf(maxInput - minOf(maxOutput, MAX_OUTPUT_RESERVE), maxInput / 2)

        fun threshold(percent: Int): Int =
            minOf(effective * percent.coerceIn(30, 95) / 100, effective - AUTO_COMPACT_BUFFER).coerceAtLeast(effective / 3)

        /** Wie viel vom Ende des Verlaufs wörtlich bleibt (automatische Komprimierung). */
        val keepTailTokens: Int = minOf(effective / 4, KEEP_TAIL_MAX_TOKENS)

        val userMessagesTokens: Int = minOf(effective / 10, USER_MESSAGES_MAX_TOKENS)
    }

    /**
     * Aktuelle Kontextgröße: zuletzt gemessene Usage plus Schätzung aller seitdem angehängten Nachrichten
     * (v. a. große Tool-Ergebnisse); ohne Messung komplett geschätzt.
     */
    fun currentTokens(conversation: Conversation, overheadTokens: Int): Int {
        val messages = synchronized(conversation) { conversation.messages.toList() }
        val measured = conversation.lastPromptTokens
        val since = conversation.lastPromptMessageCount
        if (measured > 0 && since in 1..messages.size) return measured + estimateTokens(messages.subList(since, messages.size))
        return overheadTokens + estimateTokens(PromptBuilder(CacheMode.NONE, false).sendableHistory(conversation))
    }

    fun needsCompaction(conversation: Conversation, window: Window, thresholdPercent: Int, overheadTokens: Int): Boolean =
        currentTokens(conversation, overheadTokens) > window.threshold(thresholdPercent)

    /** Provider meldet, dass der Prompt nicht mehr ins Kontextfenster passt (LiteLLM: ContextWindowExceededError). */
    fun isContextOverflow(e: LlmException): Boolean {
        val status = e.statusCode ?: return false
        if (status != 400 && status != 413 && status != 422) return false
        return OVERFLOW_PATTERN.containsMatchIn(e.message.orEmpty())
    }

    private val OVERFLOW_PATTERN = Regex(
        "context[ _-]?(length|window)|ContextWindowExceeded|prompt is too long|too many (input )?tokens|maximum context|input is too long|exceeds the (maximum|max)",
        RegexOption.IGNORE_CASE,
    )

    // ------------------------------------------------------------------ Schnittpunkt

    /**
     * Index der ersten wörtlich behaltenen Nachricht.
     * - Automatisch: ab der letzten User-Nachricht, wenn der laufende Turn ins Budget passt; sonst an einer
     *   späteren Assistant-Nachricht (saubere Grenze vor Tool-Calls); notfalls alles zusammenfassen.
     * - Manuell: alles zusammenfassen (wie `/compact` in Claude Code); Nutzernachrichten bleiben über
     *   [Compaction.userMessages] erhalten.
     * `null`, wenn es nichts Neues zu komprimieren gibt.
     */
    fun chooseCut(messages: List<ChatMessage>, start: Int, keepTailTokens: Int, manual: Boolean): Int? {
        val hasNew = (start until messages.size).any { messages[it].sentToModel }
        if (!hasNew) return null
        if (manual) return messages.size
        val lastUser = messages.indexOfLast { it.role == Role.USER }
        if (lastUser > start && estimateTokens(messages.subList(lastUser, messages.size)) <= keepTailTokens) return lastUser
        for (i in maxOf(start, lastUser) + 1 until messages.size) {
            if (messages[i].role != Role.ASSISTANT) continue
            if (estimateTokens(messages.subList(i, messages.size)) <= keepTailTokens) return i
        }
        return messages.size
    }

    // ------------------------------------------------------------------ Komprimierung

    /**
     * Komprimiert den Verlauf, meldet Fortschritt/Ergebnis an [host] und liefert die neue [Compaction]
     * (oder `null` bei „nichts zu tun“ bzw. Fehler – der Fehler steht dann als Hinweis im Chat).
     */
    suspend fun runCompaction(
        conversation: Conversation,
        host: RunHost,
        client: LiteLlmClient,
        chatModel: String,
        overheadTokens: Int,
        manual: Boolean,
        instructions: String? = null,
        runId: Int? = null,
    ): Compaction? {
        val settings = AssistantSettings.get()
        val catalog = ModelCatalog.get()
        val window = Window(catalog.maxInputTokens(chatModel), catalog.maxOutputTokens(chatModel))
        val models = listOfNotNull(settings.smallModel?.takeIf { it.isNotBlank() }, chatModel).distinct()
        host.emit(AgentEvent.Status("Kontext wird komprimiert…"))
        return try {
            val before = currentTokens(conversation, overheadTokens)
            val compaction = compact(conversation, client, models, window, before, overheadTokens, manual, instructions)
            if (compaction == null) {
                if (manual) host.append(ChatMessage(Role.NOTICE, content = "Nichts zu komprimieren.", runId = runId))
                null
            } else {
                host.append(ChatMessage(Role.NOTICE, content = noticeText(compaction), runId = runId, compaction = compaction))
                host.emit(AgentEvent.UsageUpdated(Usage(), compaction.tokensAfter, window.maxInput))
                host.persist()
                compaction
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Kontext-Komprimierung fehlgeschlagen", e)
            host.append(ChatMessage(Role.NOTICE, content = "Kontext-Komprimierung fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}", runId = runId, isError = true))
            null
        } finally {
            host.emit(AgentEvent.Status(null))
        }
    }

    fun noticeText(c: Compaction): String =
        "Kontext ${if (c.manual) "manuell " else ""}komprimiert: ~${c.tokensBefore / 1000}k → ~${c.tokensAfter / 1000}k Tokens"

    /**
     * Fasst den alten Teil zusammen und setzt [Conversation.compaction]. Das erste Modell in [models] ist
     * das kleine Modell; schlägt es fehl, wird das nächste (Chat-Modell) versucht.
     */
    suspend fun compact(
        conversation: Conversation,
        client: LiteLlmClient,
        models: List<String>,
        window: Window,
        tokensBefore: Int,
        overheadTokens: Int,
        manual: Boolean,
        instructions: String?,
    ): Compaction? {
        val messages = synchronized(conversation) { conversation.messages.toList() }
        val previous = conversation.compaction
        val start = previous?.keepFromIndex ?: 0
        val cut = chooseCut(messages, start, window.keepTailTokens, manual) ?: return null
        if (cut <= start) return null
        val range = messages.subList(start, cut)

        var summary: String? = null
        var usedModel: String? = null
        var lastError: Exception? = null
        for (model in models) {
            try {
                summary = summarize(client, model, previous, range, instructions)
                usedModel = model
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.info("Zusammenfassung mit $model fehlgeschlagen: ${e.message}")
                lastError = e
            }
        }
        if (summary.isNullOrBlank()) throw lastError ?: LlmException("Leere Zusammenfassung erhalten.")

        val files = collectFiles(previous, range)
        val draft = Compaction(
            keepFromIndex = cut,
            summary = summary,
            tokensBefore = tokensBefore,
            manual = manual,
            number = (previous?.number ?: 0) + 1,
            model = usedModel,
            userMessages = selectUserMessages(previous, range, window.userMessagesTokens),
            changedFiles = files.first,
            readFiles = files.second,
        )
        synchronized(conversation) {
            conversation.compaction = draft
            conversation.lastPromptTokens = 0
            conversation.lastPromptMessageCount = 0
        }
        val after = overheadTokens + estimateTokens(PromptBuilder(CacheMode.NONE, false).sendableHistory(conversation))
        val final = draft.copy(tokensAfter = after)
        conversation.compaction = final
        return final
    }

    /** Text, der statt der komprimierten Nachrichten an das Modell geht (deterministisch aus [Compaction]). */
    fun summaryMessage(c: Compaction): String = buildString {
        append(SUMMARY_PREFIX.replace("{n}", c.number.toString())).append("\n\n")
        append("<summary>\n").append(c.summary.trim()).append("\n</summary>")
        if (c.userMessages.isNotEmpty()) {
            append("\n\n<earlier_user_messages>\n")
            append("Verbatim messages the user sent before this point (oldest first):\n")
            c.userMessages.forEach { append("---\n").append(it.trim()).append('\n') }
            append("</earlier_user_messages>")
        }
        if (c.changedFiles.isNotEmpty() || c.readFiles.isNotEmpty()) {
            append("\n\n<files>\n")
            if (c.changedFiles.isNotEmpty()) append("Modified: ").append(c.changedFiles.joinToString(", ")).append('\n')
            if (c.readFiles.isNotEmpty()) append("Read: ").append(c.readFiles.joinToString(", ")).append('\n')
            append("</files>")
        }
    }

    private const val SUMMARY_PREFIX =
        "[Context summary #{n}] This conversation grew too large for the context window and was compacted. " +
            "Everything before this point was replaced by the summary below; all messages after it are verbatim. " +
            "Continue seamlessly from where the conversation left off. Code, line numbers and tool results quoted " +
            "in the summary may be outdated: re-read files with the tools before editing them. Tool call numbers (#n) " +
            "from before this point are no longer available."

    // ------------------------------------------------------------------ Zusammenfassen

    private data class Limits(val user: Int, val assistant: Int, val toolArgs: Int, val toolResult: Int)

    private val LIMIT_STEPS = listOf(
        Limits(6000, 4000, 300, 1500),
        Limits(4000, 2500, 200, 600),
        Limits(3000, 1500, 150, 200),
        Limits(2000, 1000, 100, 0),
    )

    private suspend fun summarize(
        client: LiteLlmClient,
        model: String,
        previous: Compaction?,
        range: List<ChatMessage>,
        instructions: String?,
    ): String {
        val catalog = ModelCatalog.get()
        val maxOutput = minOf(SUMMARY_MAX_TOKENS, catalog.info(model)?.maxOutputTokens?.takeIf { it > 0 } ?: SUMMARY_MAX_TOKENS)
        val inputBudget = (catalog.maxInputTokens(model) - maxOutput - estimateTokens(Prompts.COMPACTION) - 2_000)
            .coerceAtLeast(4_000)
        var dropped = 0
        // Wie Codex: passt die Anfrage nicht ins Fenster des kleinen Modells, ältere Teile weglassen und erneut versuchen
        repeat(3) { attempt ->
            val transcript = fitTranscript(previous, range, inputBudget, dropped)
            val user = buildString {
                append(transcript)
                if (!instructions.isNullOrBlank()) {
                    append("\n\n# Additional instructions from the user for this summary\n").append(instructions.trim())
                }
            }
            val body = buildJsonObject {
                put("model", model)
                put("messages", JsonArray(listOf(
                    buildJsonObject { put("role", "system"); put("content", Prompts.COMPACTION) },
                    buildJsonObject { put("role", "user"); put("content", user) },
                )))
                put("max_tokens", maxOutput)
            }
            try {
                return extractSummary(client.streamChat(body).content)
            } catch (e: LlmException) {
                if (!isContextOverflow(e) || attempt == 2) throw e
                dropped = maxOf(dropped * 2, range.size / 4, 1)
            }
        }
        error("unreachable")
    }

    /** Baut das Transkript und kürzt stufenweise (Tool-Ergebnisse zuerst), bis es ins Budget passt. */
    private fun fitTranscript(previous: Compaction?, range: List<ChatMessage>, budgetTokens: Int, dropOldest: Int): String {
        var messages = range.drop(dropOldest.coerceAtMost(range.size))
        for (limits in LIMIT_STEPS) {
            val text = transcript(previous, messages, limits, omitted = range.size - messages.size)
            if (estimateTokens(text) <= budgetTokens) return text
        }
        // Immer noch zu groß: älteste Nachrichten weglassen (der Rest steht ggf. in der vorherigen Zusammenfassung)
        val limits = LIMIT_STEPS.last()
        while (messages.size > 1) {
            messages = messages.drop(maxOf(1, messages.size / 10))
            val text = transcript(previous, messages, limits, omitted = range.size - messages.size)
            if (estimateTokens(text) <= budgetTokens) return text
        }
        return transcript(previous, messages, limits, omitted = range.size - messages.size).takeLast((budgetTokens * 3.5).toInt())
    }

    private fun transcript(previous: Compaction?, messages: List<ChatMessage>, l: Limits, omitted: Int): String = buildString {
        if (previous != null) {
            append("# Summary of the conversation before this part (from an earlier compaction)\n")
            append(previous.summary.trim()).append("\n\n")
        }
        append("# Conversation to summarize\n\n")
        if (omitted > 0) append("[").append(omitted).append(" older messages omitted for length]\n\n")
        for (m in messages) {
            when (m.role) {
                Role.USER -> {
                    append("USER").append(m.mode?.let { " (${it.label} mode)" }.orEmpty()).append(": ")
                    append(clip(m.display ?: m.content.orEmpty(), l.user))
                    val attachments = m.attachments.filter { !it.hidden }
                    if (attachments.isNotEmpty()) append("\n[attached: ").append(attachments.joinToString(", ") { it.summaryLabel }).append(']')
                    append("\n\n")
                }
                Role.ASSISTANT -> {
                    if (!m.content.isNullOrBlank()) append("ASSISTANT: ").append(clip(m.content, l.assistant)).append('\n')
                    m.toolCalls.forEach { append("  → tool_call ").append(it.name).append(' ').append(clip(it.arguments, l.toolArgs)).append('\n') }
                    append('\n')
                }
                Role.TOOL -> {
                    append("TOOL RESULT (").append(m.toolName).append(if (m.isError) ", error" else "").append(")")
                    if (l.toolResult > 0) append(": ").append(clip(m.content.orEmpty(), l.toolResult))
                    append("\n\n")
                }
                Role.NOTICE -> {}
            }
        }
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + " …[${text.length - max} chars cut]"

    /** Nimmt den `<summary>`-Teil; die `<analysis>`-Notizen des Modells werden verworfen. */
    fun extractSummary(raw: String): String {
        val text = raw.trim()
        Regex("<summary>(.*?)(</summary>|$)", RegexOption.DOT_MATCHES_ALL).find(text)?.let { return it.groupValues[1].trim() }
        return text.replace(Regex("<analysis>.*?(</analysis>|$)", RegexOption.DOT_MATCHES_ALL), "").trim()
    }

    // ------------------------------------------------------------------ Deterministische Teile

    /** Wie Codex: Nutzernachrichten von neu nach alt bis zum Budget; die überlaufende wird gekürzt. */
    fun selectUserMessages(previous: Compaction?, range: List<ChatMessage>, budgetTokens: Int): List<String> {
        val all = previous?.userMessages.orEmpty() + range.filter { it.role == Role.USER }
            .mapNotNull { m -> (m.display ?: m.content)?.trim()?.takeIf { it.isNotEmpty() } }
        val selected = ArrayDeque<String>()
        var remaining = budgetTokens
        for (msg in all.asReversed()) {
            val cost = estimateTokens(msg)
            if (cost <= remaining) {
                selected.addFirst(msg)
                remaining -= cost
            } else {
                val chars = ((remaining - 10) * 3.5).toInt()
                if (chars > 200) selected.addFirst(msg.take(chars) + " …[gekürzt]")
                break
            }
        }
        return selected.toList()
    }

    /** Geänderte und gelesene Dateien aus den Tool-Aufrufen (jüngste zuletzt). */
    fun collectFiles(previous: Compaction?, range: List<ChatMessage>): Pair<List<String>, List<String>> {
        val changed = LinkedHashSet(previous?.changedFiles.orEmpty())
        val read = LinkedHashSet(previous?.readFiles.orEmpty())
        fun touch(set: LinkedHashSet<String>, path: String) {
            set.remove(path); set.add(path)
        }
        val failed = range.filter { it.role == Role.TOOL && it.isError }.mapNotNull { it.toolCallId }.toSet()
        for (m in range) {
            if (m.role == Role.USER) m.attachments.filter { !it.isDirectory && it.path.isNotBlank() }.forEach { touch(read, it.path) }
            for (call in m.toolCalls) {
                if (call.id in failed) continue
                val args = try {
                    StreamAccumulator.json.parseToJsonElement(call.arguments.ifBlank { "{}" }) as? JsonObject
                } catch (_: Exception) {
                    null
                } ?: continue
                val paths = listOf("path", "from", "to").mapNotNull { (args[it] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    .filter { it.isNotBlank() && it != "." }
                if (call.name in WRITE_TOOLS) paths.forEach { touch(changed, it) } else paths.forEach { touch(read, it) }
            }
        }
        read.removeAll(changed)
        return changed.toList().takeLast(MAX_FILES) to read.toList().takeLast(MAX_FILES)
    }

    private val LOG = logger<ContextManager>()
}
