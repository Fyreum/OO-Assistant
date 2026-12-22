package oo.assistant.agent

/**
 * Minimaler YAML-Frontmatter-Parser für Regel- und Prompt-Dateien:
 *
 * ```
 * ---
 * description: Kurzbeschreibung
 * applies_to: "src/Legacy/, *.twig"
 * mode: code
 * ---
 * Inhalt …
 * ```
 *
 * Unterstützt `key: value` (optional in Anführungszeichen), Inline-Listen `[a, b]` und Block-Listen
 * (`key:` gefolgt von Zeilen `- wert`). Kommentare (` # …` außerhalb von Anführungszeichen) entfallen wie in YAML.
 * Schlüssel werden kleingeschrieben; alles andere wird ignoriert.
 */
object Frontmatter {

    data class Parsed(val fields: Map<String, List<String>>, val body: String) {
        fun value(key: String): String? = fields[key]?.firstOrNull()?.takeIf { it.isNotBlank() }
        fun list(key: String): List<String> = fields[key].orEmpty().filter { it.isNotBlank() }
    }

    fun parse(text: String): Parsed {
        val normalized = text.removePrefix("﻿").replace("\r\n", "\n")
        val lines = normalized.split('\n')
        if (lines.firstOrNull()?.trim() != "---") return Parsed(emptyMap(), normalized)
        val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return Parsed(emptyMap(), normalized)
        val fields = LinkedHashMap<String, MutableList<String>>()
        var listKey: String? = null
        for (raw in lines.subList(1, end)) {
            val line = raw.trimEnd()
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val trimmed = line.trimStart()
            if (trimmed.startsWith("- ") || trimmed == "-") {
                val key = listKey ?: continue
                fields.getOrPut(key) { mutableListOf() } += unquote(stripComment(trimmed.removePrefix("-").trim()))
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                listKey = null
                continue
            }
            val key = line.substring(0, colon).trim().lowercase()
            val value = stripComment(line.substring(colon + 1).trim())
            listKey = null
            when {
                value.isEmpty() -> {
                    listKey = key
                    fields.getOrPut(key) { mutableListOf() }
                }
                value.startsWith("[") && value.endsWith("]") ->
                    fields[key] = splitList(value.substring(1, value.length - 1)).toMutableList()
                else -> fields[key] = mutableListOf(unquote(value))
            }
        }
        val body = lines.subList(end + 1, lines.size).joinToString("\n").trimStart('\n')
        return Parsed(fields, body)
    }

    /** Kommagetrennte Liste (Werte optional in Anführungszeichen). */
    fun splitList(value: String): List<String> =
        value.split(',').map { unquote(it.trim()) }.filter { it.isNotEmpty() }

    /**
     * Entfernt einen Kommentar am Zeilenende: `#` am Anfang oder nach Leerraum, außerhalb von Anführungszeichen (`C#` und
     * `"a # b"` bleiben). Anführungszeichen zählen nur am Anfang eines Werts bzw. Listeneintrags (`Don't` öffnet keine).
     */
    private fun stripComment(value: String): String {
        var quote: Char? = null
        var atStart = true
        for ((i, c) in value.withIndex()) {
            when {
                quote != null -> if (c == quote) quote = null
                c == '#' && (i == 0 || value[i - 1].isWhitespace()) -> return value.substring(0, i).trimEnd()
                atStart && (c == '"' || c == '\'') -> quote = c
            }
            atStart = c == ',' || c == '[' || (atStart && c.isWhitespace())
        }
        return value
    }

    private fun unquote(value: String): String {
        val v = value.trim()
        if (v.length >= 2 && ((v.startsWith('"') && v.endsWith('"')) || (v.startsWith('\'') && v.endsWith('\'')))) {
            return v.substring(1, v.length - 1)
        }
        return v
    }
}
