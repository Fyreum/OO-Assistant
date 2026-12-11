package oo.assistant.llm

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Budget des API-Keys laut LiteLLM (`GET /key/info`). Beträge in US-Dollar.
 * [maxBudget] `null` = kein Limit für den Key.
 */
data class KeyQuota(
    val spend: Double,
    val maxBudget: Double?,
    val budgetResetAt: Instant? = null,
    val budgetDuration: String? = null,
    val keyAlias: String? = null,
) {
    val remaining: Double? get() = maxBudget?.let { (it - spend).coerceAtLeast(0.0) }

    /** Verbrauchter Anteil 0..1 (nur mit Limit). */
    val usedFraction: Double? get() = maxBudget?.let { if (it <= 0.0) 1.0 else (spend / it).coerceIn(0.0, 1.0) }

    companion object {
        /** Liest die Antwort von `/key/info` (`{"key": …, "info": {…}}`); `null`, wenn kein Verbrauch enthalten ist. */
        fun parse(response: String): KeyQuota? {
            val root = StreamAccumulator.json.parseToJsonElement(response).asObjectOrNull() ?: return null
            val info = root["info"].asObjectOrNull() ?: root
            val budgetTable = info["litellm_budget_table"].asObjectOrNull()
            val spend = info.double("spend") ?: return null
            return KeyQuota(
                spend = spend,
                maxBudget = info.double("max_budget") ?: budgetTable?.double("max_budget"),
                budgetResetAt = info.str("budget_reset_at")?.let(::parseInstant),
                budgetDuration = info.str("budget_duration") ?: budgetTable?.str("budget_duration"),
                keyAlias = info.str("key_alias")?.takeIf { it.isNotBlank() },
            )
        }

        /** LiteLLM liefert Zeitpunkte mal mit, mal ohne Zeitzone (dann UTC). */
        internal fun parseInstant(value: String): Instant? {
            val text = value.trim().replace(' ', 'T')
            return runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(text) }.getOrNull()
                ?: runCatching { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC) }.getOrNull()
        }

        private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
    }
}
