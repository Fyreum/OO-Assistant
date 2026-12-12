package oo.assistant.tools.read

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.GlobRules
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.AgentTool
import oo.assistant.tools.DeadlineCharSequence
import oo.assistant.tools.RegexTimeoutException
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optBool
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.schema
import kotlin.math.max
import kotlin.math.min

class ReadFileTool : AgentTool {
    override val name = "read_file"
    override val access = ToolAccess.READ
    override val description = """
        Reads a text file from the project with absolute line numbers (format: "<line>\t<text>").
        Reads a window of lines (default ~300, max 500). For large files without offset/limit you get the
        line count plus an outline with line ranges instead of content - then use read_symbol or offset/limit.
        Unsaved editor changes are included.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        integer("offset", "1-based first line to read.")
        integer("limit", "Number of lines to read (max 500).")
    }

    override fun describeCall(args: JsonObject): String = buildString {
        append(args.optString("path").orEmpty())
        args.optInt("offset")?.let { append(":").append(it) }
    }

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        if (file.isDirectory) return ListDirectoryTool.listing(ctx, file, 1)
        val offset = args.optInt("offset")
        val limit = args.optInt("limit")
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val total = ToolSupport.lineCount(doc)
            val rel = ctx.sandbox.relativePath(file)
            if (total == 0) return@smartReadAction ToolResult("$rel ist leer.", summary = "leer")

            if (offset == null && limit == null && total > ctx.settings.largeFileLineThreshold) {
                val outline = ToolSupport.outline(ctx.project, file, doc)
                if (outline.isNotEmpty()) {
                    val text = buildString {
                        append("$rel hat $total Zeilen (große Datei) – Inhalt nicht vollständig geladen.\n")
                        append("Gliederung mit Zeilenbereichen:\n")
                        append(ToolSupport.renderOutline(outline))
                        append("\nLies gezielt mit read_symbol(path, symbol) oder read_file(path, offset, limit).")
                    }
                    return@smartReadAction ToolResult(ToolSupport.truncate(text, ctx.settings.maxToolResultChars), summary = "$total Zeilen, Gliederung")
                }
            }

            val from = (offset ?: 1).coerceIn(1, total)
            val count = (limit ?: ctx.settings.readWindowLines).coerceIn(1, ctx.settings.maxReadWindowLines)
            val to = min(total, from + count - 1)
            val key = "$rel:$from-$to"
            ctx.readCache.check(key, doc.modificationStamp)?.let { previous ->
                return@smartReadAction ToolResult(
                    "$rel Zeilen $from–$to sind unverändert seit Tool-Aufruf #$previous (Inhalt siehe dort).",
                    summary = "unverändert",
                )
            }
            ctx.readCache.remember(key, doc.modificationStamp, ctx.callNumber)
            val text = buildString {
                append("$rel (Zeilen $from–$to von $total)\n")
                append(ToolSupport.numbered(doc, from, to))
                if (to < total) append("… weitere Zeilen ab offset=${to + 1}\n")
            }
            ToolResult(ToolSupport.truncate(text, ctx.settings.maxToolResultChars), summary = "Zeilen $from–$to/$total")
        }
    }
}

class ReadSymbolTool : AgentTool {
    override val name = "read_symbol"
    override val access = ToolAccess.READ
    override val description = """
        Reads exactly one code element (class, method, function, property...) incl. its doc comment, with line numbers.
        Symbol syntax: "ClassName::method", "ClassName", "functionName". Preferred way to read parts of large files.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        string("symbol", "Symbol path, e.g. 'InvoiceService::approve'.")
    }

    override fun describeCall(args: JsonObject) = "${args.optString("path")} › ${args.optString("symbol")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val symbol = args.reqString("symbol")
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val rel = ctx.sandbox.relativePath(file)
            val outline = ToolSupport.outline(ctx.project, file, doc)
            val matches = ToolSupport.findSymbol(outline, symbol).filter { it.startLine > 0 }
            if (matches.isEmpty()) {
                val available = ToolSupport.flatten(outline).take(80).joinToString(", ") { it.name.substringBefore('(') }
                return@smartReadAction ToolResult.error("Symbol '$symbol' nicht in $rel gefunden. Vorhandene Symbole: $available")
            }
            val sb = StringBuilder()
            for (m in matches.take(3)) {
                val length = m.endLine - m.startLine + 1
                if (length > ctx.settings.maxReadWindowLines && m.children.isNotEmpty()) {
                    sb.append("$rel › ${m.name} [${m.startLine}-${m.endLine}] ist groß ($length Zeilen). Untergeordnete Symbole:\n")
                    sb.append(ToolSupport.renderOutline(m.children.map { it }))
                    sb.append("Lies einzelne Untersymbole mit read_symbol.\n\n")
                    continue
                }
                val to = min(m.endLine, m.startLine + ctx.settings.maxReadWindowLines * 2 - 1)
                val key = "$rel:${m.startLine}-$to"
                val previous = ctx.readCache.check(key, doc.modificationStamp)
                if (previous != null) {
                    sb.append("$rel › ${m.name} (Zeilen ${m.startLine}–$to) unverändert seit Tool-Aufruf #$previous.\n")
                    continue
                }
                ctx.readCache.remember(key, doc.modificationStamp, ctx.callNumber)
                sb.append("$rel › ${m.name} (Zeilen ${m.startLine}–$to)\n")
                sb.append(ToolSupport.numbered(doc, m.startLine, to))
                if (to < m.endLine) sb.append("… gekürzt, weiter mit read_file(offset=${to + 1})\n")
                sb.append('\n')
            }
            if (matches.size > 3) sb.append("(${matches.size - 3} weitere Treffer ausgelassen – Symbolpfad präzisieren)\n")
            ToolResult(ToolSupport.truncate(sb.toString(), ctx.settings.maxToolResultChars), summary = "${matches.size} Treffer")
        }
    }
}

class SearchInFileTool : AgentTool {
    override val name = "search_in_file"
    override val access = ToolAccess.READ
    override val description = "Searches a single (possibly large) file for a text or regex and returns matching lines with context and line numbers."
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        string("query", "Text or regular expression.")
        boolean("regex", "Interpret query as regular expression (default false).")
        boolean("case_sensitive", "Case sensitive (default false).")
        integer("context", "Context lines before/after each match (default 2, max 10).")
    }

    override fun describeCall(args: JsonObject) = "'${args.optString("query")}' in ${args.optString("path")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val query = args.reqString("query")
        val regex = buildRegex(query, args.optBool("regex") == true, args.optBool("case_sensitive") == true)
        val context = (args.optInt("context") ?: 2).coerceIn(0, 10)
        // Unter der Read-Action nur einen unveränderlichen Schnappschuss holen: Das Matching einer
        // (womöglich katastrophalen) Regex darf keine Write-Actions blockieren.
        val (rel, snapshot) = readAction {
            ctx.sandbox.relativePath(file) to TextSnapshot.of(ToolSupport.document(file))
        }
        val hits = try {
            withContext(Dispatchers.Default) { findHits(snapshot, regex, coroutineContext.job) }
        } catch (_: RegexTimeoutException) {
            return ToolResult.error(REGEX_TOO_EXPENSIVE)
        } catch (_: StackOverflowError) {
            return ToolResult.error(REGEX_TOO_EXPENSIVE)
        }
        val total = snapshot.lineCount
        if (hits.isEmpty()) return ToolResult("Keine Treffer für '$query' in $rel.", summary = "0 Treffer")
        val sb = StringBuilder("${hits.size} Treffer in $rel ($total Zeilen):\n")
        var lastPrinted = 0
        for (hit in hits.take(MAX_HITS)) {
            val from = max(hit - context, lastPrinted + 1)
            val to = min(total, hit + context)
            if (from > lastPrinted + 1 && lastPrinted > 0) sb.append("--\n")
            if (from <= to) snapshot.appendNumbered(sb, from, to)
            lastPrinted = max(lastPrinted, to)
        }
        if (hits.size > MAX_HITS) sb.append("… ${hits.size - MAX_HITS} weitere Treffer\n")
        return ToolResult(ToolSupport.truncate(sb.toString(), ctx.settings.maxToolResultChars), summary = "${hits.size} Treffer")
    }

    /** Zeilenweises Matching mit Zeitbudget; prüft Abbruch zwischen den Zeilen und während des Matchings. */
    private fun findHits(snapshot: TextSnapshot, regex: Regex, job: Job): List<Int> {
        val guarded = DeadlineCharSequence(snapshot.text, DeadlineCharSequence.deadlineAfterMillis(REGEX_BUDGET_MS)) {
            job.ensureActive()
            ProgressManager.checkCanceled()
        }
        val hits = ArrayList<Int>()
        for (line in 1..snapshot.lineCount) {
            guarded.check()
            if (regex.containsMatchIn(guarded.subSequence(snapshot.start(line), snapshot.end(line)))) hits += line
        }
        return hits
    }

    /** Unveränderlicher Text + Zeilengrenzen eines Documents (in einer Read-Action erzeugt). */
    private class TextSnapshot(val text: CharSequence, private val starts: IntArray, private val ends: IntArray) {
        val lineCount: Int get() = starts.size

        fun start(line1: Int): Int = starts[line1 - 1]

        fun end(line1: Int): Int = ends[line1 - 1]

        /** Gleiches Format wie [ToolSupport.numbered]. */
        fun appendNumbered(sb: StringBuilder, from: Int, to: Int) {
            for (line in from..min(to, lineCount)) {
                if (line < 1) continue
                sb.append(line).append('\t').append(text, start(line), end(line)).append('\n')
            }
        }

        companion object {
            fun of(doc: Document): TextSnapshot {
                val count = ToolSupport.lineCount(doc)
                return TextSnapshot(
                    doc.immutableCharSequence,
                    IntArray(count) { doc.getLineStartOffset(it) },
                    IntArray(count) { doc.getLineEndOffset(it) },
                )
            }
        }
    }

    companion object {
        private const val MAX_HITS = 60
        private const val REGEX_BUDGET_MS = 3_000L
        private const val REGEX_TOO_EXPENSIVE = "Regulärer Ausdruck zu aufwendig – vereinfachen oder enger fassen."
    }
}

class FileStructureTool : AgentTool {
    override val name = "get_file_structure"
    override val access = ToolAccess.READ
    override val description = "Returns the outline (classes, methods, functions, fields) of a file with line ranges. Cheap way to understand a file before reading it."
    override val inputSchema = schema { string("path", "File path relative to the project root.") }
    override fun describeCall(args: JsonObject) = args.optString("path").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val outline = ToolSupport.outline(ctx.project, file, doc)
            val rel = ctx.sandbox.relativePath(file)
            if (outline.isEmpty()) return@smartReadAction ToolResult("Keine Struktur für $rel verfügbar (${ToolSupport.lineCount(doc)} Zeilen).")
            ToolResult(
                ToolSupport.truncate("$rel (${ToolSupport.lineCount(doc)} Zeilen)\n" + ToolSupport.renderOutline(outline), ctx.settings.maxToolResultChars),
                summary = "${ToolSupport.flatten(outline).size} Elemente",
            )
        }
    }
}

class ListDirectoryTool : AgentTool {
    override val name = "list_directory"
    override val access = ToolAccess.READ
    override val description = "Lists files and folders of a project directory (default: project root). Excluded folders are marked and not expanded."
    override val inputSchema = schema {
        string("path", "Directory relative to the project root (default '.').", required = false)
        integer("depth", "Recursion depth 1-4 (default 1).")
    }
    override fun describeCall(args: JsonObject) = args.optString("path") ?: "."

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val dir = ctx.sandbox.findForRead(args.optString("path") ?: ".")
        if (!dir.isDirectory) throw ToolInputException("'${dir.name}' ist kein Ordner.")
        return listing(ctx, dir, (args.optInt("depth") ?: 1).coerceIn(1, 4))
    }

    companion object {
        private const val MAX_ENTRIES = 400

        suspend fun listing(ctx: ToolContext, dir: VirtualFile, depth: Int): ToolResult = readAction {
            val index = ProjectFileIndex.getInstance(ctx.project)
            val sb = StringBuilder("${ctx.sandbox.relativePath(dir).ifEmpty { "." }}/\n")
            var count = 0
            fun walk(d: VirtualFile, level: Int) {
                val children = d.children.sortedWith(compareBy<VirtualFile>({ !it.isDirectory }, { it.name.lowercase() }))
                for (child in children) {
                    ProgressManager.checkCanceled()
                    if (count >= MAX_ENTRIES) return
                    if (!ctx.sandbox.isReadAllowed(child)) continue
                    count++
                    sb.append("  ".repeat(level))
                    if (child.isDirectory) {
                        val excluded = index.isExcluded(child)
                        sb.append(child.name).append('/')
                        if (excluded) sb.append("  [excluded]")
                        sb.append('\n')
                        if (!excluded && level < depth) walk(child, level + 1)
                    } else {
                        sb.append(child.name).append("  (").append(formatSize(child.length)).append(")\n")
                    }
                }
            }
            walk(dir, 1)
            if (count >= MAX_ENTRIES) sb.append("… Ausgabe nach $MAX_ENTRIES Einträgen gekürzt – geringere Tiefe oder Unterordner wählen.\n")
            ToolResult(sb.toString(), summary = "$count Einträge")
        }

        private fun formatSize(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> "${bytes / (1024 * 1024)} MB"
        }
    }
}

class FindFilesTool : AgentTool {
    override val name = "find_files"
    override val access = ToolAccess.READ
    override val description = """
        Finds project files by name or glob using the IDE file index. Without '/' the pattern matches file names
        (e.g. "*Controller.php", "UserRepository"), with '/' it matches relative paths (e.g. "src/**/Entity/*.php").
    """.trimIndent()
    override val inputSchema = schema {
        string("pattern", "File name, glob or path glob.")
        integer("limit", "Max results (default 100).")
    }
    override fun describeCall(args: JsonObject) = args.optString("pattern").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val raw = args.reqString("pattern").trim().replace('\\', '/')
        val limit = (args.optInt("limit") ?: 100).coerceIn(1, 500)
        val hasWildcard = raw.contains('*') || raw.contains('?')
        val byPath = raw.contains('/')
        val glob = if (hasWildcard || byPath) raw.removePrefix("./") else "*$raw*"
        val regex = Regex(GlobRules.globToRegex(glob), RegexOption.IGNORE_CASE)
        return readAction {
            val results = mutableListOf<String>()
            var total = 0
            ProjectFileIndex.getInstance(ctx.project).iterateContent { file ->
                ProgressManager.checkCanceled()
                if (!file.isDirectory && ctx.sandbox.isReadAllowed(file)) {
                    val rel = ctx.sandbox.relativePath(file)
                    val subject = if (byPath) rel else file.name
                    if (regex.matches(subject)) {
                        total++
                        if (results.size < limit) results += rel
                    }
                }
                true
            }
            if (results.isEmpty()) return@readAction ToolResult("Keine Dateien für '$raw' gefunden.", summary = "0 Dateien")
            results.sort()
            val text = results.joinToString("\n") + if (total > limit) "\n… $total Treffer insgesamt, Muster präzisieren." else ""
            ToolResult(text, summary = "$total Dateien")
        }
    }
}

/** Obergrenze für Suchbegriffe/reguläre Ausdrücke des Modells. */
internal const val MAX_QUERY_LENGTH = 1000

internal fun buildRegex(query: String, isRegex: Boolean, caseSensitive: Boolean): Regex {
    if (query.length > MAX_QUERY_LENGTH) throw ToolInputException("Suchbegriff zu lang (${query.length} Zeichen, max. $MAX_QUERY_LENGTH).")
    val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
    return try {
        if (isRegex) Regex(query, options) else Regex(Regex.escape(query), options)
    } catch (e: Exception) {
        throw ToolInputException("Ungültiger regulärer Ausdruck: ${e.message}")
    }
}
