package oo.assistant.llm

import kotlinx.serialization.Serializable

@Serializable
data class ToolCall(val id: String, val name: String, val arguments: String)

@Serializable
data class Usage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    /** Aus dem Cache gelesene Input-Tokens (OpenAI: cached_tokens, Anthropic: cache_read_input_tokens). */
    val cachedTokens: Int = 0,
    /** Anthropic: beim Schreiben in den Cache verarbeitete Tokens. */
    val cacheCreationTokens: Int = 0,
) {
    val cacheHitRate: Double get() = if (promptTokens <= 0) 0.0 else cachedTokens.toDouble() / promptTokens

    operator fun plus(other: Usage) = Usage(
        promptTokens + other.promptTokens,
        completionTokens + other.completionTokens,
        cachedTokens + other.cachedTokens,
        cacheCreationTokens + other.cacheCreationTokens,
    )
}

/**
 * Thinking-Block eines Anthropic-Modells (über LiteLLM als `thinking_blocks`).
 * Muss bei Tool-Schleifen mit aktivem Thinking unverändert (inkl. Signatur) zurückgeschickt werden.
 */
@Serializable
data class ThinkingBlock(
    val type: String = "thinking",
    val thinking: String? = null,
    val signature: String? = null,
    /** Nur `redacted_thinking`: verschlüsselter Inhalt. */
    val data: String? = null,
)

data class CompletionResult(
    val content: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val usage: Usage?,
    val thinkingBlocks: List<ThinkingBlock> = emptyList(),
    /** Lesbarer Gedankengang (`reasoning_content` bzw. Text der Thinking-Blöcke) – nur für die Anzeige. */
    val reasoning: String = "",
) {
    /** Das Modell hat nachgedacht (auch wenn der Provider den Text nicht übermittelt). */
    val thought: Boolean get() = reasoning.isNotBlank() || thinkingBlocks.isNotEmpty()
}

data class ModelInfo(
    val name: String,
    val maxInputTokens: Int?,
    val maxOutputTokens: Int?,
    val supportsFunctionCalling: Boolean?,
    val provider: String?,
    /** `supports_reasoning` aus der LiteLLM-Modellinfo (null = unbekannt). */
    val supportsReasoning: Boolean? = null,
    /** Explizite Angaben `supports_<stufe>_reasoning_effort` (z. B. none, minimal, xhigh). */
    val reasoningEfforts: Map<ReasoningEffort, Boolean> = emptyMap(),
    /** Zugrunde liegendes Modell aus `litellm_params.model`, z. B. `anthropic/claude-sonnet-4-5`. */
    val underlyingModel: String? = null,
    /** `supports_vision` (Bilder in Nachrichten); null = unbekannt. */
    val supportsVision: Boolean? = null,
    /** Preise laut LiteLLM-Kostentabelle (USD pro Token); null = unbekannt. */
    val inputCostPerToken: Double? = null,
    val outputCostPerToken: Double? = null,
)

class LlmException(message: String, val statusCode: Int? = null, cause: Throwable? = null) : RuntimeException(message, cause)
