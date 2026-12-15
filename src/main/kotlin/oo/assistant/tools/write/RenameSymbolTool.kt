package oo.assistant.tools.write

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.refactoring.rename.RenameProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.containers.MultiMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.beforeWrite
import oo.assistant.tools.checkWriteScope
import oo.assistant.tools.resolveForWrite
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.read.PsiLocator
import oo.assistant.tools.reqString
import oo.assistant.tools.schema

/** Umbenennen über die echte Rename-Refaktorierung der IDE (alle Referenzen werden angepasst). */
class RenameSymbolTool : AgentTool {
    override val name = "rename_symbol"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = """
        Renames a symbol (class, method, function, variable, property) and updates all references project-wide using
        the IDE's rename refactoring. Identify the symbol by file + line + identifier.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File containing the symbol occurrence (relative to project root).")
        integer("line", "1-based line where the symbol occurs.", required = true)
        string("symbol", "Current identifier as written on that line.")
        string("new_name", "New name.")
    }
    override fun describeCall(args: JsonObject) = "${args.optString("symbol")} → ${args.optString("new_name")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val file = ctx.sandbox.findForRead(args.reqString("path"))
        val line = args.optInt("line") ?: throw ToolInputException("Parameter 'line' fehlt.")
        val symbol = args.reqString("symbol")
        val newName = args.reqString("new_name").trim()
        if (newName.isEmpty()) throw ToolInputException("new_name ist leer.")

        val (target, files) = smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val psi = ToolSupport.psiFile(ctx.project, file) ?: throw ToolInputException("Keine PSI.")
            val t = PsiLocator.targets(psi, PsiLocator.offset(doc, line, symbol)).firstOrNull()
                ?: throw ToolInputException("Symbol '$symbol' in Zeile $line nicht auflösbar.")
            val declFile = t.containingFile?.virtualFile ?: throw ToolInputException("Deklaration ohne Datei.")
            val set = LinkedHashSet<VirtualFile>()
            set += declFile
            ReferencesSearch.search(t, GlobalSearchScope.projectScope(ctx.project)).forEach(com.intellij.util.Processor { ref ->
                ref.element.containingFile?.virtualFile?.let { set += it }
                true
            })
            t to set.toList()
        }
        // Alle betroffenen Dateien müssen im Projekt liegen, beschreibbar sein und im Schreibbereich liegen – sonst
        // wird die ganze Umbenennung abgelehnt (nie nur ein Teil davon).
        val snapshots = mutableListOf<Pair<String, String>>()
        for (vf in files) {
            val rel = ctx.sandbox.relativePath(vf)
            try {
                ctx.resolveForWrite(rel)
                // Benennt die Refaktorierung die Datei mit um (PHP-Klasse → Datei), muss auch der neue Name erlaubt sein
                if (ctx.writeScope != null && vf.nameWithoutExtension == symbol) {
                    val renamed = rel.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } +
                        newName + (vf.extension?.let { ".$it" } ?: "")
                    ctx.checkWriteScope(renamed)
                }
            } catch (e: AccessDeniedException) {
                return ToolResult.error(
                    "Umbenennen abgebrochen, nichts wurde geändert: betroffene Datei '$rel' darf nicht geändert werden (${e.message}).",
                )
            }
            snapshots += rel to FileWrites.readText(vf)
        }
        snapshots.forEach { (rel, content) -> ctx.beforeWrite(rel, content) }
        // Relative Pfade vor dem Umbenennen merken: Die Refaktorierung kann Dateien mit umbenennen (PHP-Klasse → Datei).
        val pathsBefore = files.associateWith { ctx.sandbox.relativePath(it) }

        val conflicts = mutableListOf<String>()
        withContext(Dispatchers.EDT) {
            val processor = object : RenameProcessor(ctx.project, target, newName, false, false) {
                override fun showConflicts(conflicts: MultiMap<PsiElement, String>, usages: Array<out UsageInfo>?): Boolean {
                    if (!conflicts.isEmpty) {
                        conflicts.values().forEach { conflictsOut(it) }
                        return false
                    }
                    return true
                }

                private fun conflictsOut(message: String) {
                    conflicts += message.replace(Regex("<[^>]+>"), "")
                }
            }
            processor.setPreviewUsages(false)
            processor.run()
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        if (conflicts.isNotEmpty()) {
            return ToolResult.error("Umbenennen wegen Konflikten abgebrochen:\n" + conflicts.take(10).joinToString("\n") { "- $it" })
        }
        // Von der Refaktorierung umbenannte/verschobene Dateien: neuen Pfad als "existierte vorher nicht" erfassen. Das Review zeigt
        // dann alt = gelöscht, neu = hinzugefügt; Verwerfen stellt die alte Datei wieder her und löscht die neue.
        val renamedFiles = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        for ((vf, oldRel) in pathsBefore) {
            if (!vf.isValid) continue
            val newRel = ctx.sandbox.relativePath(vf)
            if (newRel == oldRel) continue
            // Schon geschehen: in jedem Fall für das Review anmelden (dort sichtbar und verwerfbar)
            ctx.beforeWrite(newRel, null, enforceScope = false)
            renamedFiles += "$oldRel → $newRel"
            try {
                ctx.resolveForWrite(newRel)
            } catch (e: AccessDeniedException) {
                warnings += "WARNUNG: Die umbenannte Datei '$newRel' liegt in einem geschützten Bereich (${e.message})."
            }
        }
        val text = buildString {
            append("OK: '$symbol' → '$newName' umbenannt (${files.size} Datei(en) betroffen): ")
            append(files.take(20).joinToString { ctx.sandbox.relativePath(it) })
            if (renamedFiles.isNotEmpty()) append("\nUmbenannte Dateien: ").append(renamedFiles.joinToString())
            warnings.forEach { append('\n').append(it) }
        }
        return ToolResult(text, summary = "${files.size} Datei(en)")
    }
}
