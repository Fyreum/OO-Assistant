package oo.assistant.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Setzt einen OpenAI-kompatiblen SSE-Stream (wie ihn LiteLLM liefert) zusammen.
 * Tool-Call-Argumente kommen fragmentiert über mehrere Chunks.
 */
class StreamAccumulator {
    private val content = StringBuilder()
    /** In Ankunftsreihenfolge; mehrere Einträge mit gleichem `index` sind möglich (s. [acceptChunk]). */
    private val toolCalls = mutableListOf<PartialToolCall>()
    /** Jüngster Tool-Call je `index` – Folge-Chunks ohne `id` gehören zu ihm. */
    private val latestByIndex = HashMap<Int, PartialToolCall>()
    private var finishReason: String? = null
    private var usage: Usage? = null
    private val thinking = mutableListOf<PartialThinking>()
    /** Lesbarer Gedankengang über alle Chunks (für die Anzeige). */
    private val reasoning = StringBuilder()
    /** Gedankengang-Text des zuletzt verarbeiteten Chunks (null = keiner). */
    var lastReasoningDelta: String? = null
        private set
    /** Der zuletzt verarbeitete Chunk gehört zum Gedankengang (auch ohne lesbaren Text, z. B. nur Signatur). */
    var lastWasThinking: Boolean = false
        private set
    /** Der zuletzt verarbeitete Chunk enthält (einen Teil von) Tool-Aufrufen. */
    var lastWasToolCall: Boolean = false
        private set
    /** Thinking-Block abgeschlossen: weiterer Gedankengang beginnt einen neuen Absatz. */
    private var reasoningBlockEnded = false
    var done: Boolean = false
        private set
    /** Der Stream wurde regulär abgeschlossen (`finish_reason` oder `[DONE]`), nicht mittendrin beendet. */
    val complete: Boolean get() = done || finishReason != null

    private class PartialThinking(val type: String, val text: StringBuilder = StringBuilder(), var signature: String? = null, var data: String? = null)

    private class PartialToolCall(
        val index: Int,
        /** Für die Ersatz-ID, falls der Provider keine liefert (erster Call je index: `call_<index>`). */
        val ordinal: Int,
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder(),
    )

    /**
     * Verarbeitet eine Zeile des SSE-Streams.
     * @return neuer Text-Delta (für Live-Anzeige) oder null.
     */
    fun acceptLine(line: String): String? {
        resetLast()
        if (!line.startsWith("data:")) return null
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) return null
        if (data == "[DONE]") {
            done = true
            return null
        }
        val obj = try {
            json.parseToJsonElement(data).jsonObject
        } catch (e: Exception) {
            return null
        }
        return acceptChunk(obj)
    }

    private fun resetLast() {
        lastReasoningDelta = null
        lastWasThinking = false
        lastWasToolCall = false
    }

    fun acceptChunk(obj: JsonObject): String? {
        resetLast()
        (obj["error"] as? JsonObject)?.let { err ->
            throw LlmException("Fehler im Stream: " + (err.str("message") ?: err.toString()))
        }
        obj["usage"]?.takeIf { it !is JsonNull }?.let { usage = parseUsage(it.jsonObject) }
        val choices = obj["choices"] as? JsonArray ?: return null
        val choice = choices.firstOrNull() as? JsonObject ?: return null
        choice.str("finish_reason")?.let { finishReason = it }
        val delta = choice["delta"] as? JsonObject ?: (choice["message"] as? JsonObject) ?: return null
        (delta["tool_calls"] as? JsonArray)?.forEachIndexed { pos, el ->
            val tc = el as? JsonObject ?: return@forEachIndexed
            lastWasToolCall = true
            val index = (tc["index"] as? JsonPrimitive)?.intOrNull ?: pos
            val id = tc.str("id")?.takeIf { it.isNotEmpty() }
            // Manche Provider (z. B. Gemini über LiteLLM) senden parallele Calls alle mit index 0:
            // eine neue, abweichende id nach bereits bekanntem Namen beginnt dann einen neuen Call.
            val existing = latestByIndex[index]?.takeUnless { p ->
                id != null && p.id.isNotEmpty() && id != p.id && p.name.isNotEmpty()
            }
            val partial = existing ?: PartialToolCall(index, ordinal = toolCalls.count { it.index == index }).also {
                toolCalls += it
                latestByIndex[index] = it
            }
            if (id != null) partial.id = id
            (tc["function"] as? JsonObject)?.let { fn ->
                fn.str("name")?.takeIf { it.isNotEmpty() }?.let { partial.name = mergeName(partial.name, it) }
                fn.str("arguments")?.let { partial.arguments.append(it) }
            }
        }
        val blocks = (delta["thinking_blocks"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        blocks.forEach { if (acceptThinking(it)) lastWasThinking = true }
        // LiteLLM liefert den Gedankengang als `reasoning_content` (alle Provider) und bei Anthropic zusätzlich in den
        // Thinking-Blöcken – je Chunk nur eine Quelle verwenden, sonst stünde der Text doppelt da
        val reasoningText = (delta.str("reasoning_content") ?: delta.str("reasoning"))?.takeIf { it.isNotEmpty() }
            ?: blocks.filter { it.str("type") != "redacted_thinking" }.mapNotNull { it.str("thinking") }
                .joinToString("").takeIf { it.isNotEmpty() }
        if (reasoningText != null) {
            val separated = if (reasoningBlockEnded && reasoning.isNotEmpty()) "\n\n" + reasoningText else reasoningText
            reasoningBlockEnded = false
            reasoning.append(separated)
            lastReasoningDelta = separated
            lastWasThinking = true
        }
        if (blocks.any { it.str("type") == "redacted_thinking" || !it.str("signature").isNullOrEmpty() }) reasoningBlockEnded = true
        val text = delta.str("content")
        if (!text.isNullOrEmpty()) {
            content.append(text)
            return text
        }
        return null
    }

    /**
     * Funktionsnamen kommen je nach Provider fragmentiert, kumulativ oder in jedem Chunk vollständig.
     * Leer → setzen; identisch → ignorieren; Erweiterung des Bisherigen → ersetzen; sonst anhängen.
     */
    private fun mergeName(current: String, incoming: String): String = when {
        current.isEmpty() -> incoming
        incoming == current -> current
        incoming.startsWith(current) -> incoming
        else -> current + incoming
    }

    /**
     * LiteLLM streamt Thinking-Blöcke stückweise (Text-Deltas, am Ende die Signatur).
     * Ein Block ist abgeschlossen, sobald er eine Signatur hat; danach beginnt ein neuer.
     * @return false, wenn der Block (noch) nichts enthält.
     */
    private fun acceptThinking(block: JsonObject): Boolean {
        val type = block.str("type") ?: "thinking"
        if (type == "redacted_thinking") {
            thinking += PartialThinking(type, data = block.str("data"))
            return true
        }
        val text = block.str("thinking").orEmpty()
        val signature = block.str("signature")?.takeIf { it.isNotEmpty() }
        if (text.isEmpty() && signature == null) return false
        val current = thinking.lastOrNull()?.takeIf { it.type == "thinking" && it.signature == null }
            ?: PartialThinking("thinking").also { thinking += it }
        current.text.append(text)
        if (signature != null) current.signature = signature
        return true
    }

    fun result(): CompletionResult = CompletionResult(
        content = content.toString(),
        // Stabil nach index sortiert: gleiche index-Werte behalten ihre Ankunftsreihenfolge
        toolCalls = toolCalls.sortedBy { it.index }.mapNotNull { p ->
            if (p.name.isBlank()) null
            else ToolCall(
                id = p.id.ifBlank { if (p.ordinal == 0) "call_${p.index}" else "call_${p.index}_${p.ordinal}" },
                name = p.name,
                arguments = p.arguments.toString().ifBlank { "{}" },
            )
        },
        finishReason = finishReason,
        usage = usage,
        // Ohne Signatur bzw. Inhalt wären die Blöcke beim Zurücksenden ungültig
        thinkingBlocks = thinking.mapNotNull { t ->
            when {
                t.type == "redacted_thinking" -> t.data?.let { ThinkingBlock(type = t.type, data = it) }
                t.signature != null -> ThinkingBlock(thinking = t.text.toString(), signature = t.signature)
                else -> null
            }
        },
        reasoning = reasoning.toString(),
    )

    companion object {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parseUsage(u: JsonObject): Usage {
            val details = u["prompt_tokens_details"] as? JsonObject
            val cached = details?.int("cached_tokens") ?: u.int("cache_read_input_tokens") ?: 0
            return Usage(
                promptTokens = u.int("prompt_tokens") ?: 0,
                completionTokens = u.int("completion_tokens") ?: 0,
                cachedTokens = cached,
                cacheCreationTokens = u.int("cache_creation_input_tokens") ?: 0,
            )
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject
