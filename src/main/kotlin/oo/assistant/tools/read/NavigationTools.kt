package oo.assistant.tools.read

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.ToolInputException
import oo.assistant.sandbox.toNioPathOrNull
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.schema
import kotlin.math.min

/** Gemeinsame Positionsauflösung: Datei + Zeile + Symbolname → PSI. */
internal object PsiLocator {
    val positionSchema = schema {
        string("path", "File containing the symbol occurrence (relative to project root).")
        integer("line", "1-based line where the symbol occurs.", required = true)
        string("symbol", "The identifier as written on that line, e.g. 'approve' or 'InvoiceService'.")
    }

    fun offset(document: Document, line: Int, symbol: String): Int {
        if (line < 1 || line > document.lineCount) throw ToolInputException("Zeile $line existiert nicht (Datei hat ${document.lineCount} Zeilen).")
        val text = ToolSupport.lineText(document, line)
        val name = symbol.removePrefix("$").substringAfterLast("::").substringAfterLast("->").substringAfterLast('\\').removeSuffix("()")
        var idx = Regex("(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])").find(text)?.range?.first ?: text.indexOf(name)
        if (idx < 0) throw ToolInputException("'$name' kommt in Zeile $line nicht vor: ${text.trim().take(160)}")
        return document.getLineStartOffset(line - 1) + idx
    }

    /** Ziele der Referenz an der Position, bzw. die Deklaration selbst. */
    fun targets(psiFile: PsiFile, offset: Int): List<PsiElement> {
        val ref = psiFile.findReferenceAt(offset)
        if (ref != null) {
            val resolved = if (ref is PsiPolyVariantReference) ref.multiResolve(false).mapNotNull { it.element } else listOfNotNull(ref.resolve())
            if (resolved.isNotEmpty()) return resolved.distinct()
        }
        val leaf = psiFile.findElementAt(offset) ?: return emptyList()
        val owner = PsiTreeUtil.getParentOfType(leaf, PsiNameIdentifierOwner::class.java, false)
        if (owner != null && owner.nameIdentifier?.textRange?.contains(offset) == true) return listOf(owner)
        val named = PsiTreeUtil.getParentOfType(leaf, PsiNamedElement::class.java, false)
        return listOfNotNull(named)
    }

    fun describe(ctx: ToolContext, element: PsiElement, maxLines: Int = 15): String {
        val nav = element.navigationElement ?: element
        val file = nav.containingFile?.virtualFile
        val name = (nav as? PsiNamedElement)?.name ?: nav.text.take(40)
        val kind = nav.javaClass.simpleName.removeSuffix("Impl")
        if (file == null) return "$name ($kind) – ohne Datei"
        val doc = FileDocumentManager.getInstance().getDocument(file) ?: return "$name ($kind) – ${file.name}"
        val range = ToolSupport.rangeWithDoc(nav)
        val start = ToolSupport.line(doc, range.first)
        val end = ToolSupport.line(doc, range.last)
        if (!ctx.sandbox.isReadAllowed(file)) {
            // Außerhalb des Projekts (z. B. PHP-Stubs, Bibliotheken außerhalb) oder gesperrt: nur Signatur.
            // Pfad-basiert (nicht per String-Präfix: "/proj" vs. "/proj2", Groß-/Kleinschreibung unter Windows).
            val root = runCatching { ctx.sandbox.policy().root }.getOrNull()
            val nio = file.toNioPathOrNull()
            val inProject = root != null && nio != null && nio.toAbsolutePath().normalize().startsWith(root)
            if (inProject) return "$name ($kind) – gesperrte Datei (Deny-List)"
            val signature = ToolSupport.lineText(doc, ToolSupport.line(doc, nav.textOffset)).trim().take(200)
            return "$name ($kind) – extern: ${file.name} (nur Signatur): $signature"
        }
        val rel = ctx.sandbox.relativePath(file)
        val to = min(end, start + maxLines - 1)
        return buildString {
            append("$name ($kind) – $rel:${ToolSupport.line(doc, nav.textOffset)} [Zeilen $start-$end]\n")
            append(ToolSupport.numbered(doc, start, to))
            if (to < end) append("… (${end - to} weitere Zeilen, read_symbol nutzen)\n")
        }
    }
}

class GoToDefinitionTool : AgentTool {
    override val name = "go_to_definition"
    override val access = ToolAccess.READ
    override val description = "Resolves a symbol occurrence (file + line + identifier) to its declaration(s) using the IDE's code insight. Returns location and the beginning of the declaration."
    override val inputSchema = PsiLocator.positionSchema
    override fun describeCall(args: JsonObject) = "${args.optString("symbol")} @ ${args.optString("path")}:${args.optInt("line")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val line = args.optInt("line") ?: throw ToolInputException("Parameter 'line' fehlt.")
        val symbol = args.reqString("symbol")
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val psi = ToolSupport.psiFile(ctx.project, file) ?: throw ToolInputException("Keine PSI für ${file.name}.")
            val targets = PsiLocator.targets(psi, PsiLocator.offset(doc, line, symbol))
            if (targets.isEmpty()) return@smartReadAction ToolResult.error("Keine Deklaration für '$symbol' in Zeile $line gefunden.")
            val text = targets.take(5).joinToString("\n") { PsiLocator.describe(ctx, it) }
            ToolResult(ToolSupport.truncate(text, ctx.settings.maxToolResultChars), summary = "${targets.size} Ziel(e)")
        }
    }
}

class FindUsagesTool : AgentTool {
    override val name = "find_usages"
    override val access = ToolAccess.READ
    override val description = "Finds all usages/references of a symbol in the project (semantic, via IDE indices). Identify the symbol by file + line + identifier (declaration or any usage)."
    override val inputSchema = schema {
        string("path", "File containing the symbol occurrence (relative to project root).")
        integer("line", "1-based line where the symbol occurs.", required = true)
        string("symbol", "The identifier as written on that line.")
        integer("limit", "Max usages (default 100).")
    }
    override fun describeCall(args: JsonObject) = "${args.optString("symbol")} @ ${args.optString("path")}:${args.optInt("line")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val line = args.optInt("line") ?: throw ToolInputException("Parameter 'line' fehlt.")
        val symbol = args.reqString("symbol")
        val limit = (args.optInt("limit") ?: 100).coerceIn(1, 500)
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val psi = ToolSupport.psiFile(ctx.project, file) ?: throw ToolInputException("Keine PSI für ${file.name}.")
            val target = PsiLocator.targets(psi, PsiLocator.offset(doc, line, symbol)).firstOrNull()
                ?: return@smartReadAction ToolResult.error("Symbol '$symbol' in Zeile $line konnte nicht aufgelöst werden.")
            val lines = sortedSetOf<String>()
            var total = 0
            ReferencesSearch.search(target, GlobalSearchScope.projectScope(ctx.project)).forEach(Processor { ref ->
                ProgressManager.checkCanceled()
                val el = ref.element
                val vf = el.containingFile?.virtualFile ?: return@Processor true
                if (!ctx.sandbox.isReadAllowed(vf)) return@Processor true
                val d = FileDocumentManager.getInstance().getDocument(vf) ?: return@Processor true
                val l = ToolSupport.line(d, el.textRange.startOffset + ref.rangeInElement.startOffset)
                total++
                lines += "${ctx.sandbox.relativePath(vf)}:$l: ${ToolSupport.lineText(d, l).trim().take(200)}"
                lines.size < limit
            })
            val header = "Verwendungen von ${(target as? PsiNamedElement)?.name ?: symbol}: ${lines.size}${if (lines.size >= limit) "+ (Limit erreicht)" else ""}\n"
            if (lines.isEmpty()) return@smartReadAction ToolResult("Keine Verwendungen von '$symbol' im Projekt gefunden.", summary = "0 Verwendungen")
            ToolResult(ToolSupport.truncate(header + lines.joinToString("\n"), ctx.settings.maxToolResultChars), summary = "$total Verwendungen")
        }
    }
}

class FindImplementationsTool : AgentTool {
    override val name = "find_implementations"
    override val access = ToolAccess.READ
    override val description = "Finds implementations/overrides of an interface, abstract class or method (via IDE 'Go to Implementation')."
    override val inputSchema = PsiLocator.positionSchema
    override fun describeCall(args: JsonObject) = "${args.optString("symbol")} @ ${args.optString("path")}:${args.optInt("line")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val line = args.optInt("line") ?: throw ToolInputException("Parameter 'line' fehlt.")
        val symbol = args.reqString("symbol")
        return smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val psi = ToolSupport.psiFile(ctx.project, file) ?: throw ToolInputException("Keine PSI für ${file.name}.")
            val target = PsiLocator.targets(psi, PsiLocator.offset(doc, line, symbol)).firstOrNull()
                ?: return@smartReadAction ToolResult.error("Symbol '$symbol' in Zeile $line konnte nicht aufgelöst werden.")
            val results = mutableListOf<String>()
            DefinitionsScopedSearch.search(target, GlobalSearchScope.projectScope(ctx.project)).forEach(Processor { impl ->
                ProgressManager.checkCanceled()
                val vf = impl.containingFile?.virtualFile
                if (vf != null && ctx.sandbox.isReadAllowed(vf)) {
                    val d = FileDocumentManager.getInstance().getDocument(vf)
                    if (d != null) {
                        val name = (impl as? PsiNamedElement)?.name ?: impl.javaClass.simpleName
                        results += "$name – ${ctx.sandbox.relativePath(vf)}:${ToolSupport.line(d, impl.textOffset)}"
                    }
                }
                results.size < 200
            })
            if (results.isEmpty()) return@smartReadAction ToolResult("Keine Implementierungen gefunden.", summary = "0")
            ToolResult(results.sorted().joinToString("\n"), summary = "${results.size} Implementierungen")
        }
    }
}
