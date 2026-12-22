package oo.assistant.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Einzelne Hilfsanfrage ohne Tools und Verlauf (Titel, Commit-Message, Commit-Prüfung). */
object UtilityRequest {
    /**
     * [maxTokens] schließt bei Reasoning-Modellen die Denk-Tokens ein und darf daher nicht zu knapp sein – sonst kommt
     * eine leere Antwort. Mit [reasoning] = false wird das Nachdenken abgeschaltet, sofern das Modell das kann.
     */
    fun body(model: String, system: String, user: String, maxTokens: Int, reasoning: Boolean = true): JsonObject {
        val catalog = ModelCatalog.get()
        return buildJsonObject {
            put("model", model)
            put("messages", JsonArray(listOf(
                buildJsonObject { put("role", "system"); put("content", system) },
                buildJsonObject { put("role", "user"); put("content", user) },
            )))
            put("max_tokens", minOf(maxTokens, catalog.maxOutputTokens(model)))
            if (!reasoning && ReasoningEffort.NONE in ReasoningSupport.levels(model, catalog.info(model))) {
                put("reasoning_effort", ReasoningEffort.NONE.apiValue)
            }
        }
    }
}
