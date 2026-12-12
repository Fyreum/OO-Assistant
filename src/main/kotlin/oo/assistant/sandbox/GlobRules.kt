package oo.assistant.sandbox

/**
 * gitignore-ähnliche Muster, case-insensitive (Windows):
 * - `name`        → passt auf jedes Pfadsegment beliebiger Tiefe (Datei oder Ordner inkl. Inhalt)
 * - `dir/`        → nur Ordner (inkl. Inhalt)
 * - `config/secret.php` → verankert relativ zum Projekt-Root; `*` = beliebige Zeichen im Segment,
 *   doppelter Stern = beliebig viele Segmente
 * - `!muster`     → hebt einen vorherigen Treffer wieder auf (letzter Treffer gewinnt)
 *
 * Mit [layered] werden mehrere Ebenen (z. B. firmenweit, global, Projekt) getrennt ausgewertet:
 * Ein Pfad ist gesperrt, sobald irgendeine Ebene ihn sperrt. `!` wirkt nur innerhalb der eigenen
 * Ebene – ein über das Repository geteiltes `!muster` kann so keine globalen Sperren aufheben.
 */
class GlobRules private constructor(layerPatterns: Array<out List<String>>) {
    private data class Rule(val negate: Boolean, val regex: Regex, val basename: Boolean, val dirOnly: Boolean)

    /** Eine einzige Ebene (bisheriges Verhalten). */
    constructor(patterns: List<String>) : this(arrayOf(patterns))

    private val layers: List<List<Rule>> =
        layerPatterns.map { layer -> layer.mapNotNull { parse(it) } }.filter { it.isNotEmpty() }

    val isEmpty: Boolean get() = layers.isEmpty()

    /** @param relativePath Pfad relativ zum Root mit `/` als Trenner. */
    fun matches(relativePath: String, isDirectory: Boolean = false): Boolean {
        if (layers.isEmpty()) return false
        val segments = relativePath.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        return layers.any { layerMatches(it, segments, isDirectory) }
    }

    private fun layerMatches(rules: List<Rule>, segments: List<String>, isDirectory: Boolean): Boolean {
        var result = false
        for (rule in rules) {
            if (ruleMatches(rule, segments, isDirectory)) result = !rule.negate
        }
        return result
    }

    private fun ruleMatches(rule: Rule, segments: List<String>, isDirectory: Boolean): Boolean {
        for (i in segments.indices) {
            val isLast = i == segments.lastIndex
            // Ein Treffer auf ein übergeordnetes Segment ist immer ein Ordner.
            val segmentIsDir = !isLast || isDirectory
            if (rule.dirOnly && !segmentIsDir) continue
            val candidate = if (rule.basename) segments[i] else segments.subList(0, i + 1).joinToString("/")
            if (rule.regex.matches(candidate)) return true
        }
        return false
    }

    companion object {
        /**
         * Mehrere getrennt ausgewertete Ebenen: gesperrt, wenn eine Ebene sperrt;
         * Negationen (`!`) heben nur Treffer derselben Ebene auf.
         */
        fun layered(vararg layers: List<String>): GlobRules = GlobRules(layers)

        private fun parse(raw: String): Rule? {
            var p = raw.trim()
            if (p.isEmpty() || p.startsWith("#")) return null
            val negate = p.startsWith("!")
            if (negate) p = p.substring(1)
            p = p.replace('\\', '/')
            val dirOnly = p.endsWith("/")
            p = p.trimEnd('/')
            val anchored = p.startsWith("/")
            if (anchored) p = p.substring(1)
            if (p.isEmpty()) return null
            val basename = !anchored && !p.contains('/')
            return Rule(negate, Regex(globToRegex(p), RegexOption.IGNORE_CASE), basename, dirOnly)
        }

        internal fun globToRegex(glob: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                        // "**/" = null oder mehr Segmente, "**" am Ende = alles
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.*/)?"); i += 3; continue
                        }
                        sb.append(".*"); i += 2; continue
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    "\\.[]{}()+-^$|".indexOf(c) >= 0 -> sb.append('\\').append(c)
                    else -> sb.append(c)
                }
                i++
            }
            return sb.toString()
        }
    }
}
