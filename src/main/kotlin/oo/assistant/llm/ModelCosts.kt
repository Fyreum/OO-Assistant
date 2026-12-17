package oo.assistant.llm

/** Preisklasse eines Modells (Anzeige als farbiges Geld-Icon in der Modellauswahl). */
enum class CostTier(val label: String) {
    LOW("günstig"),
    MEDIUM("mittel"),
    HIGH("teuer"),
}

/**
 * Ordnet Modelle anhand ihres Preises pro 1 Mio. Ausgabe-Tokens einer [CostTier] zu.
 *
 * Quelle ist die Kostentabelle von LiteLLM (`output_cost_per_token` in `/model/info`). Fehlt der Preis (unbekanntes
 * oder sehr neues Modell, Proxy ohne Kostentabelle), entscheidet die Modellfamilie anhand des Namens.
 */
object ModelCosts {
    /** Vorgaben in USD pro 1 Mio. Ausgabe-Tokens: Haiku (≤ 5) grün, Sonnet (10–15) orange, Opus (20–25) rot. */
    const val DEFAULT_MEDIUM_FROM = 8.0
    const val DEFAULT_HIGH_FROM = 18.0

    /** Ausgabepreis in USD pro 1 Mio. Tokens laut Modellinfo; null = unbekannt. */
    fun outputPerMillion(info: ModelInfo?): Double? {
        val output = info?.outputCostPerToken?.takeIf { it > 0 }
        if (output != null) return output * 1_000_000
        // Nur Eingabepreis bekannt: Ausgabe kostet bei allen drei Anbietern etwa das Fünffache
        return info?.inputCostPerToken?.takeIf { it > 0 }?.let { it * 5 * 1_000_000 }
    }

    fun inputPerMillion(info: ModelInfo?): Double? = info?.inputCostPerToken?.takeIf { it > 0 }?.let { it * 1_000_000 }

    /** Preisklasse; null = weder Preis noch Modellfamilie bekannt. */
    fun tier(model: String, info: ModelInfo?, mediumFrom: Double, highFrom: Double): CostTier? {
        outputPerMillion(info)?.let { return tierForPrice(it, mediumFrom, highFrom) }
        return byName(info?.underlyingModel) ?: byName(model)
    }

    fun tierForPrice(outputPerMillion: Double, mediumFrom: Double, highFrom: Double): CostTier = when {
        outputPerMillion >= highFrom -> CostTier.HIGH
        outputPerMillion >= mediumFrom -> CostTier.MEDIUM
        else -> CostTier.LOW
    }

    /** Einordnung bekannter Modellfamilien ohne Preisangabe. */
    internal fun byName(name: String?): CostTier? {
        if (name.isNullOrBlank()) return null
        val n = name.lowercase().substringAfterLast('/')
        return when {
            CHEAP.containsMatchIn(n) -> CostTier.LOW
            EXPENSIVE.containsMatchIn(n) -> CostTier.HIGH
            MID.containsMatchIn(n) -> CostTier.MEDIUM
            else -> null
        }
    }

    private val CHEAP = Regex("""haiku|(^|[^a-z])(mini|nano|flash|lite)([^a-z]|$)""")
    private val EXPENSIVE = Regex("""opus|fable|mythos|(gpt-[0-9.]+|o[134])-pro|(^|[^a-z0-9])o1([^a-z0-9]|$)""")
    private val MID = Regex("""sonnet|gpt-|gemini|(^|[^a-z0-9])o[34]([^a-z0-9]|$)""")
}
