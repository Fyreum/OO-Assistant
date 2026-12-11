package oo.assistant.tools.read

import com.intellij.find.FindModel
import com.intellij.find.impl.FindInProjectUtil
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optBool
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.schema
import java.util.concurrent.atomic.AtomicInteger

/** Volltextsuche über den Trigram-Index der IDE ("Find in Files"). */
class SearchTextTool : AgentTool {
    override val name = "search_text"
    override val access = ToolAccess.READ
    override val description = """
        Full-text search across the project using the IDE's index (like "Find in Files"). Returns "path:line: text".
        Use file_mask (e.g. "*.php" or "*.php,*.twig") and/or directory to narrow down.
    """.trimIndent()
    override val inputSchema = schema {
        string("query", "Text or regular expression.")
        boolean("regex", "Interpret query as regular expression (default false).")
        boolean("case_sensitive", "Case sensitive (default false).")
        boolean("whole_words", "Whole words only (default false).")
        string("file_mask", "Comma separated file masks, e.g. '*.php,*.phtml'.", required = false)
        string("directory", "Restrict to a directory relative to the project root.", required = false)
        integer("limit", "Max matches (default 80, max 300).")
    }

    override fun describeCall(args: JsonObject) = buildString {
        append("'").append(args.optString("query")).append("'")
        args.optString("file_mask")?.let { append(" ").append(it) }
        args.optString("directory")?.let { append(" in ").append(it) }
    }

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val query = args.reqString("query")
        if (query.isBlank()) throw ToolInputException("query darf nicht leer sein.")
        val limit = (args.optInt("limit") ?: 80).coerceIn(1, 300)
        val directory = args.optString("directory")?.takeIf { it.isNotBlank() && it != "." }?.let { ctx.sandbox.findForRead(it) }
        val model = FindModel().apply {
            stringToFind = query
            isRegularExpressions = args.optBool("regex") == true
            isCaseSensitive = args.optBool("case_sensitive") == true
            isWholeWordsOnly = args.optBool("whole_words") == true
            isMultipleFiles = true
            isFindAll = true
            searchContext = FindModel.SearchContext.ANY
            fileFilter = args.optString("file_mask")?.takeIf { it.isNotBlank() }
            if (directory != null) {
                isProjectScope = false
                directoryName = directory.path
                isWithSubdirectories = true
            } else {
                isProjectScope = true
            }
        }
        if (model.isRegularExpressions) buildRegex(query, true, model.isCaseSensitive)

        data class Hit(val file: VirtualFile, val offset: Int)
        val hits = mutableListOf<Hit>()
        val total = AtomicInteger()
        withContext(Dispatchers.IO) {
            val indicator = EmptyProgressIndicator()
            val handle = coroutineContext.job.invokeOnCompletion { indicator.cancel() }
            try {
                val presentation = FindInProjectUtil.setupProcessPresentation(false, FindInProjectUtil.setupViewPresentation(false, model))
                ProgressManager.getInstance().runProcess({
                    FindInProjectUtil.findUsages(model, ctx.project, indicator, presentation, emptySet(), Processor<UsageInfo> { usage ->
                        val file = usage.virtualFile
                        if (file != null && ctx.sandbox.isReadAllowed(file)) {
                            val n = total.incrementAndGet()
                            if (n <= limit) synchronized(hits) { hits += Hit(file, usage.navigationOffset) }
                            n < limit * 3
                        } else true
                    })
                }, indicator)
            } finally {
                handle.dispose()
            }
        }
        if (hits.isEmpty()) return ToolResult("Keine Treffer für '$query'.", summary = "0 Treffer")
        return readAction {
            val sb = StringBuilder()
            val byFile = hits.groupBy { it.file }
            for ((file, fileHits) in byFile.entries.sortedBy { ctx.sandbox.relativePath(it.key) }) {
                val doc = FileDocumentManager.getInstance().getDocument(file) ?: continue
                val rel = ctx.sandbox.relativePath(file)
                val lines = fileHits.map { ToolSupport.line(doc, it.offset) }.distinct().sorted()
                for (line in lines) {
                    sb.append(rel).append(':').append(line).append(": ")
                        .append(ToolSupport.lineText(doc, line).trim().take(220)).append('\n')
                }
            }
            val shown = hits.size
            if (total.get() > shown) sb.append("… mindestens ${total.get()} Treffer, $shown angezeigt. Suche eingrenzen (file_mask/directory).\n")
            ToolResult(ToolSupport.truncate(sb.toString(), ctx.settings.maxToolResultChars), summary = "${total.get()} Treffer")
        }
    }
}

/** Semantische Symbolsuche über die "Go to Class/Symbol"-Indizes der IDE. */
class SearchSymbolTool : AgentTool {
    override val name = "search_symbol"
    override val access = ToolAccess.READ
    override val description = """
        Finds classes, interfaces, functions, methods, constants by (partial) name using the IDE's symbol index
        ("Go to Symbol"). Returns name, kind, location (path:line). Supports CamelHump-like partial names.
    """.trimIndent()
    override val inputSchema = schema {
        string("query", "Symbol name or part of it, e.g. 'InvoiceRepo' or 'approve'.")
        enum("kind", "Restrict to classes only or all symbols (default all).", listOf("class", "all"))
        integer("limit", "Max results (default 40).")
    }
    override fun describeCall(args: JsonObject) = "'${args.optString("query")}'"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val query = args.reqString("query").trim()
        if (query.length < 2) throw ToolInputException("query muss mindestens 2 Zeichen haben.")
        val limit = (args.optInt("limit") ?: 40).coerceIn(1, 200)
        val classesOnly = args.optString("kind") == "class"
        return smartReadAction(ctx.project) {
            val scope = GlobalSearchScope.projectScope(ctx.project)
            val contributors = ChooseByNameContributor.CLASS_EP_NAME.extensionList +
                (if (classesOnly) emptyList() else ChooseByNameContributor.SYMBOL_EP_NAME.extensionList)
            val matcher = SymbolMatcher(query)
            val seen = HashSet<String>()
            val results = mutableListOf<Pair<Int, String>>()
            for (contributor in contributors) {
                ProgressManager.checkCanceled()
                val names = LinkedHashSet<String>()
                if (contributor is ChooseByNameContributorEx) {
                    contributor.processNames({ n -> if (matcher.matches(n)) names += n; true }, scope, null)
                } else {
                    contributor.getNames(ctx.project, false).filterTo(names) { matcher.matches(it) }
                }
                for (n in names.sortedBy { matcher.rank(it) }.take(limit * 2)) {
                    val items: List<NavigationItem> = if (contributor is ChooseByNameContributorEx) {
                        val list = mutableListOf<NavigationItem>()
                        contributor.processElementsWithName(n, { list += it; true }, FindSymbolParameters.wrap(query, scope))
                        list
                    } else {
                        contributor.getItemsByName(n, query, ctx.project, false).toList()
                    }
                    for (item in items) {
                        val element = item as? PsiElement ?: continue
                        val file = element.containingFile?.virtualFile ?: continue
                        if (!ctx.sandbox.isReadAllowed(file)) continue
                        val doc = FileDocumentManager.getInstance().getDocument(file) ?: continue
                        val line = ToolSupport.line(doc, element.textOffset)
                        val rel = ctx.sandbox.relativePath(file)
                        val key = "$rel:$line:$n"
                        if (!seen.add(key)) continue
                        val kind = element.javaClass.simpleName.removeSuffix("Impl")
                        val location = item.presentation?.locationString?.let { " $it" } ?: ""
                        results += matcher.rank(n) to "$n ($kind$location) – $rel:$line"
                    }
                }
            }
            if (results.isEmpty()) return@smartReadAction ToolResult("Keine Symbole für '$query' gefunden.", summary = "0 Symbole")
            val sorted = results.sortedBy { it.first }.map { it.second }
            val text = sorted.take(limit).joinToString("\n") + if (sorted.size > limit) "\n… ${sorted.size} Treffer, Anfrage präzisieren." else ""
            ToolResult(text, summary = "${sorted.size} Symbole")
        }
    }

    private class SymbolMatcher(query: String) {
        private val q = query.lowercase()
        private val humps = Regex(query.map { if (it.isUpperCase()) "${Regex.escape(it.toString())}[a-z0-9_]*" else Regex.escape(it.toString()) }.joinToString(""))

        fun matches(name: String): Boolean = name.lowercase().contains(q) || humps.containsMatchIn(name)

        fun rank(name: String): Int = when {
            name.equals(q, ignoreCase = true) -> 0
            name.lowercase().startsWith(q) -> 1
            name.lowercase().contains(q) -> 2
            else -> 3
        } * 1000 + name.length
    }
}
