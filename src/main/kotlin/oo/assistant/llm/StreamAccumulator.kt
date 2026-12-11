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
    private val toolCalls = sortedMapOf<Int, PartialToolCall>()
    private var finishReason: String? = null
    private var usage: Usage? = null
    var done: Boolean = false
        private set

    private class PartialToolCall(var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder())

    /**
     * Verarbeitet eine Zeile des SSE-Streams.
     * @return neuer Text-Delta (für Live-Anzeige) oder null.
     */
    fun acceptLine(line: String): String? {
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

    fun acceptChunk(obj: JsonObject): String? {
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
            val index = (tc["index"] as? JsonPrimitive)?.intOrNull ?: pos
            val partial = toolCalls.getOrPut(index) { PartialToolCall() }
            tc.str("id")?.takeIf { it.isNotEmpty() }?.let { partial.id = it }
            (tc["function"] as? JsonObject)?.let { fn ->
                fn.str("name")?.takeIf { it.isNotEmpty() }?.let { partial.name += it }
                fn.str("arguments")?.let { partial.arguments.append(it) }
            }
        }
        val text = delta.str("content")
        if (!text.isNullOrEmpty()) {
            content.append(text)
            return text
        }
        return null
    }

    fun result(): CompletionResult = CompletionResult(
        content = content.toString(),
        toolCalls = toolCalls.entries.mapNotNull { (index, p) ->
            if (p.name.isBlank()) null
            else ToolCall(id = p.id.ifBlank { "call_$index" }, name = p.name, arguments = p.arguments.toString().ifBlank { "{}" })
        },
        finishReason = finishReason,
        usage = usage,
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
