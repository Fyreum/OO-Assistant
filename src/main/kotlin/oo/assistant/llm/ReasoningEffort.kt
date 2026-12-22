package oo.assistant.llm

/**
 * Reasoning-Aufwand, wie ihn LiteLLM als `reasoning_effort` annimmt und je Provider übersetzt
 * (OpenAI direkt, Anthropic/Gemini als Thinking-Budget bzw. Effort).
 * [DEFAULT] sendet nichts – dann gilt die Vorgabe des Modells bzw. der Proxy-Konfiguration.
 */
enum class ReasoningEffort(val label: String, val apiValue: String?, val description: String) {
    DEFAULT("Standard", null, "Vorgabe des Modells"),
    NONE("Aus", "none", "kein Reasoning"),
    MINIMAL("Minimal", "minimal", "sehr kurzes Nachdenken"),
    LOW("Niedrig", "low", "schnell, wenig Nachdenken"),
    MEDIUM("Mittel", "medium", "ausgewogen"),
    HIGH("Hoch", "high", "gründlich, langsamer"),
    XHIGH("Sehr hoch", "xhigh", "sehr gründlich"),
    MAX("Maximal", "max", "maximaler Aufwand"),
    ;

    override fun toString(): String = label

    companion object {
        fun fromApiValue(value: String): ReasoningEffort? = entries.firstOrNull { it.apiValue == value.lowercase() }
    }
}

/**
 * Ermittelt, welche Reasoning-Stufen ein Modell unterstützt.
 * Quellen (in dieser Reihenfolge): LiteLLM-Modellinfo (`supports_reasoning`, `supports_<stufe>_reasoning_effort`)
 * und bekannte Modellfamilien anhand des Namens (Alias oder zugrunde liegendes Modell).
 * Unbekannte Modelle ohne Reasoning-Kennzeichnung bekommen nur „Standard“ – ein unbekannter Parameter
 * würde sonst je nach Proxy-Konfiguration zu einem Fehler führen.
 */
object ReasoningSupport {
    private val BASE = setOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)

    fun levels(model: String?, info: ModelInfo?): List<ReasoningEffort> {
        if (model.isNullOrBlank() || info?.supportsReasoning == false) return listOf(ReasoningEffort.DEFAULT)
        val named = byName(info?.underlyingModel) ?: byName(model)
        val flags = info?.reasoningEfforts.orEmpty()
        val supported = HashSet<ReasoningEffort>()
        when {
            !named.isNullOrEmpty() -> supported += named
            info?.supportsReasoning == true || flags.values.any { it } -> supported += BASE
        }
        for ((level, ok) in flags) if (ok) supported += level else supported -= level
        return ReasoningEffort.entries.filter { it == ReasoningEffort.DEFAULT || it in supported }
    }

    /** Behält [effort], wenn das Modell die Stufe kann, sonst „Standard“. */
    fun sanitize(effort: ReasoningEffort, levels: List<ReasoningEffort>): ReasoningEffort =
        if (effort in levels) effort else ReasoningEffort.DEFAULT

    /**
     * Stufen bekannter Modellfamilien; leere Menge = bekanntes Modell ohne Reasoning, null = unbekannt.
     */
    internal fun byName(name: String?): Set<ReasoningEffort>? {
        if (name.isNullOrBlank()) return null
        val n = name.lowercase().substringAfterLast('/')
        GPT5.find(n)?.let { m ->
            val minor = m.groupValues[1].toIntOrNull() ?: 0
            return when {
                "chat" in n -> emptySet()
                Regex("""(^|-)pro($|-)""").containsMatchIn(n.substringAfter(m.value)) -> setOf(ReasoningEffort.HIGH)
                "codex" in n -> BASE + if (minor >= 2 || "max" in n) setOf(ReasoningEffort.XHIGH) else emptySet()
                minor == 0 -> BASE + ReasoningEffort.MINIMAL
                minor == 1 -> BASE + ReasoningEffort.NONE
                else -> BASE + ReasoningEffort.NONE + ReasoningEffort.XHIGH
            }
        }
        if (O_SERIES.containsMatchIn(n)) return BASE
        if (Regex("""(^|[^a-z0-9])gpt-(3|4)""").containsMatchIn(n)) return emptySet()
        if ("claude" in n) return if (OLD_CLAUDE.containsMatchIn(n)) emptySet() else BASE
        GEMINI.find(n)?.let { m ->
            val major = m.groupValues[1].toInt()
            val minor = m.groupValues[2].toIntOrNull() ?: 0
            return if (major >= 3 || (major == 2 && minor >= 5)) BASE else emptySet()
        }
        return null
    }

    /**
     * Soll die Zusammenfassung des Gedankengangs angefordert werden (`thinking = adaptive, display = summarized`)?
     * Nur bei Claude-Modellen, die ihn sonst weglassen – und nur, wenn sie ohnehin nachdenken: Opus 4.7/4.8 denken
     * ohne Angabe nicht nach, der Parameter würde es bei „Standard“ ([effort] = null) ungefragt einschalten.
     */
    fun requestsThinkingSummary(model: String, info: ModelInfo?, effort: String?): Boolean {
        if (info?.supportsReasoning == false || effort == ReasoningEffort.NONE.apiValue) return false
        val name = effectiveName(model, info)
        return omitsThinkingByDefault(name) && (effort != null || thinksByDefault(name))
    }

    /**
     * Denkt das Modell voraussichtlich nach, bevor es antwortet? Nur für Claude: dort kommt der Gedankengang erst
     * blockweise oder gar nicht an, die Anzeige soll trotzdem sofort erscheinen.
     */
    fun expectsThinking(model: String, info: ModelInfo?, effort: String?): Boolean {
        if (info?.supportsReasoning == false || effort == ReasoningEffort.NONE.apiValue) return false
        val name = effectiveName(model, info)
        if ("claude" !in name.lowercase()) return false
        return if (effort == null) thinksByDefault(name) else !byName(name).isNullOrEmpty()
    }

    /**
     * Name, der über modellspezifische Parameter entscheidet: das zugrunde liegende Modell, sofern seine Familie
     * erkennbar ist. Der Alias zählt nur, wenn es fehlt oder nichts verrät (z. B. eine Bedrock-ARN).
     */
    private fun effectiveName(model: String, info: ModelInfo?): String =
        info?.underlyingModel?.takeIf { byName(it) != null } ?: model

    /** Claude ab Generation 5 (samt Fable, Mythos) denkt auch ohne `thinking`-Angabe nach. */
    private fun thinksByDefault(name: String): Boolean =
        omitsThinkingByDefault(name) && claudeMajor(name).let { it == null || it >= 5 }

    private fun claudeMajor(name: String): Int? =
        CLAUDE_FAMILY.find(name.lowercase().substringAfterLast('/'))?.groupValues?.get(2)?.toInt()

    /**
     * Neuere Claude-Modelle (ab Opus 4.7, Generation 5, Fable, Mythos) übermitteln den Gedankengang nur auf Anfrage
     * (`thinking.display = "summarized"`); ohne sie kommen leere Thinking-Blöcke. Ältere Modelle senden die
     * Zusammenfassung von selbst bzw. kennen adaptives Thinking nicht – dort darf der Parameter nicht gesendet werden.
     */
    fun omitsThinkingByDefault(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val n = name.lowercase().substringAfterLast('/')
        if ("claude" !in n) return false
        if ("fable" in n || "mythos" in n) return true
        val m = CLAUDE_FAMILY.find(n) ?: return false
        val major = m.groupValues[2].toInt()
        val minor = m.groupValues[3].toIntOrNull() ?: 0
        return major >= 5 || (m.groupValues[1] == "opus" && major == 4 && minor >= 7)
    }

    /** `claude-opus-4-7`, `claude-sonnet-5.5`, `claude-haiku-5` – ein Datum (`claude-3-7-sonnet-20250219`) ist keine Version. */
    private val CLAUDE_FAMILY = Regex("""(opus|sonnet|haiku)-(\d{1,2})(?!\d)(?:[-.](\d{1,2})(?!\d))?""")
    private val GPT5 = Regex("""gpt-5(?:\.(\d+))?""")
    private val O_SERIES = Regex("""(^|[^a-z0-9])o[134](-mini|-pro)?([^a-z0-9]|$)""")
    /** Claude-Modelle vor 3.7 haben kein Extended Thinking. */
    private val OLD_CLAUDE = Regex("""claude-(instant|2|3)([.-](?!7)|$)""")
    private val GEMINI = Regex("""gemini-(\d+)(?:\.(\d+))?""")
}
