package oo.assistant.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Argumente von Tool-Aufrufen als gültiges JSON-Objekt. Ungültige Argumente dürfen nicht in den Verlauf: LiteLLM muss sie
 * bei jeder weiteren Anfrage für Claude und Gemini übersetzen und lehnt sonst den ganzen Chat ab.
 */
object ToolArguments {
    /** Ersatz für Argumente, die sich nicht retten lassen. */
    const val EMPTY = "{}"

    /**
     * [raw] als streng gültiges JSON (unser Parser ist nachsichtiger als der des Proxys, z. B. bei Strings ohne
     * Anführungszeichen); `null`, wenn [raw] unvollständig oder kein JSON-Objekt ist.
     */
    fun normalize(raw: String): String? {
        if (raw.isBlank()) return EMPTY
        val parsed = parse(raw) ?: return null
        return strict(parsed).toString()
    }

    /** Für den Versand gespeicherter Aufrufe – auch aus älteren Chats, deren Argumente noch ungeprüft gespeichert wurden. */
    fun sendable(stored: String): String = normalize(stored) ?: EMPTY

    private fun parse(raw: String): JsonObject? =
        runCatching { StreamAccumulator.json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun strict(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { strict(it.value) })
        is JsonArray -> JsonArray(element.map { strict(it) })
        is JsonNull -> element
        is JsonPrimitive -> if (element.isString || LITERAL.matches(element.content)) element else JsonPrimitive(element.content)
    }

    private val LITERAL = Regex("""true|false|null|-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")
}
