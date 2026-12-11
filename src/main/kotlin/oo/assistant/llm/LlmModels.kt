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

data class CompletionResult(
    val content: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val usage: Usage?,
)

data class ModelInfo(
    val name: String,
    val maxInputTokens: Int?,
    val maxOutputTokens: Int?,
    val supportsFunctionCalling: Boolean?,
    val provider: String?,
)

class LlmException(message: String, val statusCode: Int? = null, cause: Throwable? = null) : RuntimeException(message, cause)
