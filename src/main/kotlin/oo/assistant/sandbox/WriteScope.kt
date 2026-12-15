package oo.assistant.sandbox

/**
 * Schreibbereich eines umsetzenden Sub-Agenten: Pfade bzw. Globs relativ zum Projekt-Root, immer verankert.
 * `src/Checkout/` = Ordner samt Inhalt, `src/Checkout/Cart.php` = eine Datei, `src/**/Payment*.php` = Glob.
 * Lesen ist davon unberührt; geprüft wird der aufgelöste, relative Pfad (nach [PathPolicy.resolveForWrite]).
 */
class WriteScope(patterns: List<String>) {
    val patterns: List<String> = patterns.map(::normalize).filter { it.isNotEmpty() }.distinct()

    // Verankert („/…“): ohne Schrägstrich würde ein Muster sonst wie in .gitignore auf jeden gleichnamigen Pfad passen
    private val rules = GlobRules(this.patterns.map { "/$it" })

    fun allows(relativePath: String): Boolean = rules.matches(relativePath)

    /**
     * Könnten sich die Bereiche überschneiden? Bewusst vorsichtig: verglichen wird der feste Teil jedes Musters
     * (Segmente vor dem ersten Platzhalter) – ist einer Präfix des anderen, gelten die Bereiche als überschneidend.
     */
    fun overlaps(other: WriteScope): Boolean =
        patterns.any { a -> other.patterns.any { b -> isPrefix(fixedPart(a), fixedPart(b)) || isPrefix(fixedPart(b), fixedPart(a)) } }

    fun describe(): String = patterns.joinToString(", ")

    override fun toString(): String = describe()

    companion object {
        private val WILDCARD = Regex("""[*?\[]""")
        private val TOO_BROAD = setOf("", ".", "*", "**", "*/**", "**/*")

        private fun normalize(raw: String): String {
            var p = raw.trim().replace('\\', '/')
            while (p.startsWith("./")) p = p.substring(2)
            return p.trimStart('/')
        }

        /** Fehlermeldung für ungültige Muster, sonst `null`. */
        fun validate(patterns: List<String>): String? {
            if (patterns.none { it.isNotBlank() }) return "write_scope ist leer – gib die Dateien bzw. Ordner an, die die Aufgabe ändern darf."
            for (raw in patterns) {
                val p = normalize(raw)
                when {
                    p.startsWith("!") -> return "write_scope '$raw': Negationen (!) sind nicht erlaubt."
                    Regex("""^[A-Za-z]:""").containsMatchIn(p) -> return "write_scope '$raw': nur Pfade relativ zum Projekt-Root."
                    p.split('/').any { it == ".." } -> return "write_scope '$raw': '..' ist nicht erlaubt."
                    p.trimEnd('/') in TOO_BROAD || p.startsWith("**") ->
                        return "write_scope '$raw' ist zu breit – grenze auf die Ordner oder Dateien der Aufgabe ein."
                }
            }
            return null
        }

        private fun fixedPart(pattern: String): List<String> =
            pattern.trimEnd('/').split('/').takeWhile { !WILDCARD.containsMatchIn(it) }.map { it.lowercase() }

        private fun isPrefix(prefix: List<String>, of: List<String>): Boolean =
            prefix.size <= of.size && prefix.indices.all { prefix[it] == of[it] }
    }
}
