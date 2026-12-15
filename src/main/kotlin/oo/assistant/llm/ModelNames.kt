package oo.assistant.llm

/**
 * Löst Modellangaben aus Tool-Argumenten auf die Modell-IDs des Proxys auf. Das Modell gibt oft Namen weiter, wie der
 * Nutzer sie schreibt („Sonnet 5.5“): verglichen wird ohne Groß-/Kleinschreibung und Sonderzeichen.
 */
object ModelNames {
    sealed interface Resolution {
        data class Found(val id: String) : Resolution
        data class Failed(val message: String) : Resolution
    }

    /** [available] leer = Katalog nicht geladen: Angabe unverändert übernehmen (der Proxy meldet Fehler selbst). */
    fun resolve(raw: String, available: List<String>): Resolution {
        val wanted = raw.trim()
        if (available.isEmpty()) return Resolution.Found(wanted)
        available.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { return Resolution.Found(it) }
        val key = key(wanted)
        if (key.isEmpty()) return Resolution.Failed("Leere Modellangabe.")
        // Auch mit Provider-Präfix („anthropic/claude-…“) eindeutig, wenn nur das Präfix den Unterschied macht
        val candidates = available.filter { key(it).contains(key) || key(it.substringAfterLast('/')).contains(key) }
        when {
            candidates.size == 1 -> return Resolution.Found(candidates.single())
            candidates.size > 1 -> {
                // Kürzester Kandidat, wenn er in allen anderen enthalten ist (z. B. Alias und datierte Version)
                val shortest = candidates.minBy { it.length }
                if (candidates.all { key(it).contains(key(shortest)) }) return Resolution.Found(shortest)
                return Resolution.Failed("Modell '$raw' ist nicht eindeutig: ${candidates.take(MAX_LISTED).joinToString(", ")}.")
            }
        }
        return Resolution.Failed(
            "Modell '$raw' ist am Proxy nicht verfügbar. Verfügbar: ${available.take(MAX_LISTED).joinToString(", ")}" +
                (if (available.size > MAX_LISTED) ", …" else "") + ".",
        )
    }

    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private const val MAX_LISTED = 40
}
