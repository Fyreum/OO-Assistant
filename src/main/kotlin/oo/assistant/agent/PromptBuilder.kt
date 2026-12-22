package oo.assistant.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import oo.assistant.chat.ChatMessage
import oo.assistant.chat.Conversation
import oo.assistant.chat.ImageRef
import oo.assistant.chat.Role
import oo.assistant.llm.ToolArguments
import oo.assistant.settings.CacheMode

/**
 * Baut Requests strikt von stabil nach volatil:
 *   Tools → System (statisch) → eingefrorene Regeln/Projektkontext [Breakpoint A]
 *   → Verlauf (append-only) [Breakpoint C = Ende des vorherigen Requests, Breakpoint B = letzte Nachricht]
 * Vergangene Nachrichten werden nie verändert. Volatiles (Modus, aktuelle Datei) steckt in der jeweiligen
 * User-Nachricht und wird mit ihr eingefroren.
 */
class PromptBuilder(
    private val cacheMode: CacheMode,
    private val longTtl: Boolean,
    /** Thinking-Blöcke früherer Antworten mitsenden (nur Anthropic-Modelle verstehen sie). */
    private val sendThinking: Boolean = false,
    /**
     * Liefert angehängte Bilder als `data:`-URL; `null` = Bilder nicht senden (Modell ohne Bildunterstützung) –
     * die Nachricht erhält dann einen festen Hinweis statt der Bilder.
     */
    private val images: ((ImageRef) -> String?)? = null,
) {
    data class Built(val body: JsonObject, val lastMessageIndex: Int)

    fun build(
        conversation: Conversation,
        model: String,
        tools: JsonArray,
        maxTokens: Int,
        previousBreakpoint: Int?,
        /** LiteLLM `reasoning_effort` (z. B. "high"); null = Vorgabe des Modells. */
        reasoningEffort: String? = null,
        /** `tool_choice`: "auto" (Standard) oder "none" (Abschlussantwort erzwingen, Tools bleiben für den Cache definiert). */
        toolChoice: String = "auto",
        /** OpenAI `prompt_cache_key`; Sub-Agenten nutzen den Schlüssel des Eltern-Chats (gleicher Präfix). */
        cacheKey: String = conversation.id,
    ): Built {
        val anthropic = cacheMode == CacheMode.ANTHROPIC
        val messages = mutableListOf<JsonObject>()

        // System: statischer Teil + eingefrorener Kontext
        val frozen = conversation.frozenContext.orEmpty()
        if (anthropic) {
            messages += buildJsonObject {
                put("role", "system")
                put("content", buildJsonArray {
                    add(textBlock(Prompts.SYSTEM, cache = frozen.isEmpty(), ttlLong = longTtl))
                    if (frozen.isNotEmpty()) add(textBlock(frozen, cache = true, ttlLong = longTtl))
                })
            }
        } else {
            messages += buildJsonObject {
                put("role", "system")
                put("content", if (frozen.isEmpty()) Prompts.SYSTEM else Prompts.SYSTEM + "\n\n" + frozen)
            }
        }

        val history = sendableHistory(conversation)
        val lastIndex = history.lastIndex
        history.forEachIndexed { i, msg ->
            val breakpoint = anthropic && (i == lastIndex || (previousBreakpoint != null && i == previousBreakpoint && i < lastIndex))
            messages += toApi(msg, breakpoint)
        }

        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(messages))
            if (tools.isNotEmpty()) {
                put("tools", tools)
                put("tool_choice", toolChoice)
            }
            put("max_tokens", maxTokens)
            if (reasoningEffort != null) put("reasoning_effort", reasoningEffort)
            if (cacheMode == CacheMode.OPENAI) put("prompt_cache_key", "oo-" + cacheKey)
        }
        return Built(body, lastIndex)
    }

    /**
     * Nachrichten, die an das Modell gehen: Zusammenfassung (falls kompaktiert) + Rest wörtlich.
     * Unbeantwortete Tool-Calls (z. B. nach Abbruch) bekommen ein deterministisches Platzhalter-Ergebnis.
     */
    fun sendableHistory(conversation: Conversation): List<ChatMessage> {
        val compaction = conversation.compaction
        val all = synchronized(conversation) { conversation.messages.toList() }
        val source = all.withIndex()
            .filter { compaction == null || it.index >= compaction.keepFromIndex }
            .map { it.value }
            .filter { it.sentToModel && !isEmptyAnswer(it) }
        val result = mutableListOf<ChatMessage>()
        if (compaction != null) {
            // Wie Codex: Zusammenfassung als User-Nachricht mit festem Präfix; der Text ist deterministisch (Cache-Präfix)
            result += ChatMessage(Role.USER, content = ContextManager.summaryMessage(compaction), createdAt = 0)
        }
        var i = 0
        while (i < source.size) {
            val msg = source[i]
            if (msg.role == Role.TOOL) {
                // Tool-Ergebnis ohne vorangehenden Call (z. B. Schnitt bei Kompaktierung) – überspringen
                val prev = result.lastOrNull()
                val belongs = prev != null && (prev.role == Role.TOOL || (prev.role == Role.ASSISTANT && prev.toolCalls.isNotEmpty()))
                if (!belongs) {
                    i++; continue
                }
            }
            result += msg
            if (msg.role == Role.ASSISTANT && msg.toolCalls.isNotEmpty()) {
                val answered = HashSet<String>()
                var j = i + 1
                while (j < source.size && source[j].role == Role.TOOL) {
                    source[j].toolCallId?.let { answered += it }
                    result += source[j]
                    j++
                }
                for (call in msg.toolCalls) {
                    if (call.id !in answered) {
                        result += ChatMessage(Role.TOOL, content = "Nicht ausgeführt (Lauf abgebrochen).", toolCallId = call.id, toolName = call.name, isError = true, createdAt = 0)
                    }
                }
                i = j
                continue
            }
            i++
        }
        return result
    }

    /**
     * Antwort ohne Text und ohne Tool-Aufruf (z. B. Ausgabelimit schon beim Nachdenken erreicht): Anbieter lehnen sie
     * in jeder weiteren Anfrage ab. Sie bleibt im Verlauf sichtbar, wird aber nie gesendet.
     */
    private fun isEmptyAnswer(msg: ChatMessage): Boolean =
        msg.role == Role.ASSISTANT && msg.content.isNullOrBlank() && msg.toolCalls.isEmpty()

    private fun toApi(msg: ChatMessage, breakpoint: Boolean): JsonObject = buildJsonObject {
        when (msg.role) {
            Role.USER -> {
                put("role", "user")
                val attached = msg.attachments.mapNotNull { it.image }
                if (attached.isEmpty()) {
                    put("content", content(msg.content.orEmpty(), breakpoint))
                } else {
                    put("content", withImages(msg.content.orEmpty(), attached, breakpoint))
                }
            }
            Role.ASSISTANT -> {
                put("role", "assistant")
                val text = msg.content.orEmpty()
                if (text.isBlank()) put("content", JsonNull) else put("content", content(text, breakpoint && msg.toolCalls.isEmpty()))
                if (sendThinking && msg.thinkingBlocks.isNotEmpty()) {
                    put("thinking_blocks", buildJsonArray {
                        for (block in msg.thinkingBlocks) add(buildJsonObject {
                            put("type", block.type)
                            block.thinking?.let { put("thinking", it) }
                            block.signature?.let { put("signature", it) }
                            block.data?.let { put("data", it) }
                        })
                    })
                }
                if (msg.toolCalls.isNotEmpty()) {
                    put("tool_calls", buildJsonArray {
                        for (call in msg.toolCalls) add(buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", call.name)
                                put("arguments", ToolArguments.sendable(call.arguments))
                            }
                        })
                    })
                }
            }
            Role.TOOL -> {
                put("role", "tool")
                put("tool_call_id", msg.toolCallId.orEmpty())
                put("content", content(msg.content.orEmpty().ifEmpty { "(leer)" }, breakpoint))
            }
            Role.NOTICE -> error("NOTICE wird nicht gesendet")
        }
    }

    /**
     * Bilder vor dem Text (empfohlene Reihenfolge der Anbieter); der Cache-Breakpoint sitzt auf dem letzten Teil,
     * damit die Bilder zum gecachten Präfix gehören. Fehlende Bilder ersetzt ein deterministischer Hinweis.
     */
    private fun withImages(text: String, attached: List<ImageRef>, breakpoint: Boolean): JsonArray = buildJsonArray {
        var missing = 0
        for (image in attached) {
            val url = images?.invoke(image)
            if (url == null) {
                missing++
                continue
            }
            add(buildJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", url) }
            })
        }
        val note = when {
            missing == 0 -> ""
            images == null -> "\n\n[$missing attached image(s) omitted: the current model does not accept images]"
            else -> "\n\n[$missing attached image(s) no longer available]"
        }
        add(textBlock(text + note, cache = breakpoint, ttlLong = false))
    }

    private fun content(text: String, breakpoint: Boolean): JsonElement =
        if (breakpoint) buildJsonArray { add(textBlock(text, cache = true, ttlLong = false)) } else JsonPrimitive(text)

    private fun textBlock(text: String, cache: Boolean, ttlLong: Boolean): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", text)
        if (cache) putJsonObject("cache_control") {
            put("type", "ephemeral")
            if (ttlLong) put("ttl", "1h")
        }
    }

    companion object {
        /** Claude-Modell (direkt oder über Bedrock/Vertex) – versteht `cache_control` und Thinking-Blöcke. */
        fun isAnthropic(model: String, provider: String?): Boolean {
            val m = model.lowercase()
            return "claude" in m || "anthropic" in m || provider?.lowercase() == "anthropic"
        }

        /** Ermittelt die Caching-Strategie aus Einstellung, Modellname und LiteLLM-Provider. */
        fun effectiveCacheMode(setting: CacheMode, model: String, provider: String?): CacheMode {
            if (setting != CacheMode.AUTO) return setting
            val m = model.lowercase()
            val p = provider?.lowercase().orEmpty()
            return when {
                isAnthropic(model, provider) -> CacheMode.ANTHROPIC
                Regex("(^|[/-])(gpt|o1|o3|o4|openai|azure)").containsMatchIn(m) || p == "openai" || p == "azure" -> CacheMode.OPENAI
                else -> CacheMode.NONE
            }
        }
    }
}
