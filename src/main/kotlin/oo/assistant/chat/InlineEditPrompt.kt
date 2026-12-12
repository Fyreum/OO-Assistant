package oo.assistant.chat

/**
 * Anfrage und Antwort-Auswertung für die Inline-Bearbeitung im Editor (Strg+\). Ohne IDE-Abhängigkeiten.
 *
 * Der Bereich ist entweder eine Zeilenauswahl ([Mode.REPLACE]), eine leere Zeile, die mit neuem Code gefüllt wird
 * ([Mode.FILL]), oder eine Einfügestelle hinter der Cursorzeile ([Mode.INSERT_AFTER]).
 */
object InlineEditPrompt {
    enum class Mode { REPLACE, FILL, INSERT_AFTER }

    const val START = "<<<OO_REGION_START>>>"
    const val END = "<<<OO_REGION_END>>>"
    const val INSERT = "<<<OO_INSERT_HERE>>>"

    private const val MAX_WHOLE_LINES = 1_500
    private const val MAX_WHOLE_CHARS = 80_000
    /** Zeilen vor und nach dem Bereich, wenn die Datei zu groß für den vollständigen Text ist. */
    private const val WINDOW_LINES = 200

    /**
     * @param before Text vor dem Bereich (bei [Mode.INSERT_AFTER] bis zum Ende der Cursorzeile)
     * @param region Text des Bereichs (ganze Zeilen ohne abschließenden Umbruch; leer bei [Mode.INSERT_AFTER])
     * @param after Text nach dem Bereich
     * @param history frühere Anweisungen für diesen Bereich (bereits im [region]-Text umgesetzt)
     */
    fun build(
        path: String,
        language: String,
        before: String,
        region: String,
        after: String,
        mode: Mode,
        instruction: String,
        history: List<String> = emptyList(),
    ): String {
        val marked = when (mode) {
            Mode.REPLACE -> before + START + "\n" + region + "\n" + END + after
            Mode.FILL -> before + INSERT + after
            Mode.INSERT_AFTER -> before + "\n" + INSERT + after
        }
        val (shown, excerpt) = window(marked)
        val fence = fenceFor(shown + region)
        val totalLines = (before + region + after).count { it == '\n' } + 1
        return buildString {
            append("File: ").append(path).append(" (").append(language).append(")\n")
            if (excerpt) append("Excerpt around the region; the file has ").append(totalLines).append(" lines.\n")
            append(fence).append(fenceLanguage(path)).append('\n').append(shown).append('\n').append(fence).append("\n\n")
            when (mode) {
                Mode.REPLACE -> {
                    append("Region to change (between ").append(START).append(" and ").append(END).append("):\n")
                    append(fence).append('\n').append(region).append('\n').append(fence).append("\n\n")
                }
                Mode.FILL, Mode.INSERT_AFTER -> append("Insert new code at ").append(INSERT).append(".\n\n")
            }
            if (history.isNotEmpty()) {
                append("Earlier instructions for this region (already applied to the code above):\n")
                history.forEach { append("- ").append(it.trim()).append('\n') }
                append('\n')
            }
            append("Instruction: ").append(instruction.trim()).append("\n\n")
            append(
                when (mode) {
                    Mode.REPLACE -> "Return the complete new code for the region in one fenced code block."
                    else -> "Return only the code to insert in one fenced code block."
                },
            )
        }
    }

    /**
     * Code aus der Antwort: Inhalt des ersten Codeblocks (bei abgeschnittener Antwort bis zum Ende), sonst der ganze
     * Text. Markerzeilen, die das Modell versehentlich mitliefert, werden entfernt. `null` bei leerer Antwort.
     */
    fun extractCode(answer: String): String? {
        val lines = answer.replace("\r\n", "\n").lines()
        val open = lines.indexOfFirst { FENCE.matches(it.trimEnd()) }
        val body = if (open < 0) {
            lines
        } else {
            val marker = FENCE.matchEntire(lines[open].trimEnd())!!.groupValues[1]
            val rest = lines.drop(open + 1)
            val close = rest.indexOfFirst { it.trim().startsWith(marker) && it.trim().all { c -> c == marker[0] } }
            if (close < 0) rest else rest.take(close)
        }
        val code = body.filterNot { it.trim() in MARKERS }.joinToString("\n").trimEnd('\n')
        return code.takeIf { it.isNotBlank() }
    }

    private val FENCE = Regex("""^\s{0,3}(`{3,}|~{3,})[^`]*$""")
    private val MARKERS = setOf(START, END, INSERT)

    /** Ganzer Text oder ein Fenster um die Marker; zweiter Wert = gekürzt. */
    private fun window(marked: String): Pair<String, Boolean> {
        val lines = marked.split('\n')
        if (lines.size <= MAX_WHOLE_LINES && marked.length <= MAX_WHOLE_CHARS) return marked to false
        val first = lines.indexOfFirst { it.contains(START) || it.contains(INSERT) }.coerceAtLeast(0)
        val last = lines.indexOfLast { it.contains(END) || it.contains(INSERT) }.coerceAtLeast(first)
        val from = (first - WINDOW_LINES).coerceAtLeast(0)
        val to = (last + WINDOW_LINES).coerceAtMost(lines.lastIndex)
        val shown = buildString {
            if (from > 0) append("… (").append(from).append(" lines above omitted)\n")
            append(lines.subList(from, to + 1).joinToString("\n"))
            if (to < lines.lastIndex) append("\n… (").append(lines.lastIndex - to).append(" lines below omitted)")
        }
        return shown to true
    }

    /** Zaun, der länger ist als jede Backtick-Folge im Text. */
    private fun fenceFor(text: String): String {
        val longest = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
        return "`".repeat(maxOf(3, longest + 1))
    }

    private fun fenceLanguage(path: String): String = path.substringAfterLast('.', "").takeIf { it.length in 1..10 && it.all(Char::isLetterOrDigit) }.orEmpty()
}
