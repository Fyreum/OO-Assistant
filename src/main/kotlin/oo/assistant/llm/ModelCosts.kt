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

    /** Relative Toleranz beim Vergleich mit den Schwellen (Rundungsfehler aus Preis pro Token × 1 Mio.). */
    private const val TOLERANCE = 1e-6

    /** Gespeicherte Schwelle als Dezimalwert: `4.4f.toDouble()` wäre 4.400000095… und damit über 4,40 $. */
    fun threshold(stored: Float): Double = stored.toString().toDouble()

    /** Ausgabepreis in USD pro 1 Mio. Tokens laut Modellinfo, notfalls aus dem Eingabepreis geschätzt; null = unbekannt. */
    fun outputPerMillion(model: String, info: ModelInfo?): Double? {
        val output = info?.outputCostPerToken?.takeIf { it > 0 }
        if (output != null) return output * 1_000_000
        return inputPerMillion(info)?.let { it * (outputFactor(info?.underlyingModel) ?: outputFactor(model) ?: DEFAULT_FACTOR) }
    }

    /** Verhältnis Ausgabe- zu Eingabepreis bekannter Modellfamilien; null = unbekannte Familie. */
    private fun outputFactor(name: String?): Double? {
        val n = name?.lowercase()?.substringAfterLast('/') ?: return null
        GPT5.find(n)?.let { return if ((it.groupValues[1].toIntOrNull() ?: 0) >= 4) 6.0 else 8.0 }
        GEMINI.find(n)?.let { return if (it.groupValues[1].toInt() >= 3) 6.0 else 8.0 }
        return when {
            "claude" in n -> 5.0
            GPT4_OR_O.containsMatchIn(n) -> 4.0
            else -> null
        }
    }

    fun inputPerMillion(info: ModelInfo?): Double? = info?.inputCostPerToken?.takeIf { it > 0 }?.let { it * 1_000_000 }

    /** Preisklasse; null = weder Preis noch Modellfamilie bekannt. */
    fun tier(model: String, info: ModelInfo?, mediumFrom: Double, highFrom: Double): CostTier? {
        outputPerMillion(model, info)?.let { return tierForPrice(it, mediumFrom, highFrom) }
        return byName(info?.underlyingModel) ?: byName(model)
    }

    fun tierForPrice(outputPerMillion: Double, mediumFrom: Double, highFrom: Double): CostTier = when {
        outputPerMillion >= highFrom * (1 - TOLERANCE) -> CostTier.HIGH
        outputPerMillion >= mediumFrom * (1 - TOLERANCE) -> CostTier.MEDIUM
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

    private const val DEFAULT_FACTOR = 5.0
    private val GPT5 = Regex("""gpt-5(?:\.(\d+))?""")
    private val GEMINI = Regex("""gemini-(\d+)""")
    private val GPT4_OR_O = Regex("""gpt-4|(^|[^a-z0-9])o[134]([^a-z0-9]|$)""")
    private val CHEAP = Regex("""haiku|(^|[^a-z])(mini|nano|flash|lite)([^a-z]|$)""")
    private val EXPENSIVE = Regex("""opus|fable|mythos|(gpt-[0-9.]+|o[134])-pro|(^|[^a-z0-9])o1([^a-z0-9]|$)""")
    private val MID = Regex("""sonnet|gpt-|gemini|(^|[^a-z0-9])o[34]([^a-z0-9]|$)""")
}
