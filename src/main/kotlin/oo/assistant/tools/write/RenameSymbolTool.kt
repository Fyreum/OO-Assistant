package oo.assistant.tools.write

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.refactoring.ConflictsDialogBase
import com.intellij.refactoring.rename.RenameProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.containers.MultiMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.beforeWrite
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

        val target = smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val psi = ToolSupport.psiFile(ctx.project, file) ?: throw ToolInputException("Keine PSI.")
            val t = PsiLocator.targets(psi, PsiLocator.offset(doc, line, symbol)).firstOrNull()
                ?: throw ToolInputException("Symbol '$symbol' in Zeile $line nicht auflösbar.")
            if (t.containingFile?.virtualFile == null) throw ToolInputException("Deklaration ohne Datei.")
            t
        }
        val rename = withContext(Dispatchers.EDT) {
            CheckedRename(ctx, target, symbol, newName).also {
                it.setPreviewUsages(false)
                it.run()
                if (it.performed) FileDocumentManager.getInstance().saveAllDocuments()
            }
        }
        rename.rejection?.let { return ToolResult.error("Umbenennen abgebrochen, nichts wurde geändert: $it") }
        if (!rename.performed) {
            return ToolResult.error(
                if (rename.conflicts.isNotEmpty()) {
                    "Umbenennen wegen Konflikten abgebrochen, nichts wurde geändert:\n" + rename.conflicts.take(10).joinToString("\n") { "- $it" }
                } else {
                    "Umbenennen nicht ausgeführt, nichts wurde geändert: Die IDE hat es abgelehnt oder zeigt dem Nutzer eine Vorschau " +
                        "(unsichere, z. B. dynamische Verwendungen), die erst bestätigt werden muss."
                },
            )
        }
        val pathsBefore = rename.pathsBefore
        val files = pathsBefore.keys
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

    /**
     * Umbenennung, die vor der ersten Änderung alle betroffenen Dateien prüft und für das Review anmeldet. Welche das sind,
     * steht erst in [preprocessUsages] fest: Die IDE benennt auch überschriebene bzw. überschreibende Methoden in
     * Interfaces, Eltern- und Kindklassen samt deren Verwendungen um.
     */
    private class CheckedRename(
        private val ctx: ToolContext,
        target: PsiElement,
        private val symbol: String,
        private val newName: String,
    ) : RenameProcessor(ctx.project, target, newName, false, false) {
        /** Grund, warum die ganze Umbenennung abgelehnt wurde (nie nur ein Teil davon). */
        var rejection: String? = null
            private set
        var performed = false
            private set
        val conflicts = mutableListOf<String>()
        /** Betroffene Dateien mit ihren Pfaden vor dem Umbenennen (PHP-Klasse → Datei wird mit umbenannt). */
        val pathsBefore = LinkedHashMap<VirtualFile, String>()

        override fun preprocessUsages(refUsages: Ref<Array<UsageInfo>>): Boolean {
            if (!super.preprocessUsages(refUsages)) return false
            try {
                checkAndTrack(refUsages.get())
            } catch (e: AccessDeniedException) {
                rejection = e.message
            } catch (e: ToolInputException) {
                rejection = e.message
            }
            return rejection == null
        }

        override fun performRefactoring(usages: Array<UsageInfo>) {
            performed = true
            super.performRefactoring(usages)
        }

        /** Die IDE zeigt Konflikte in einem Dialog; bricht der Nutzer dort ab, erfährt das Modell den Grund. */
        override fun prepareConflictsDialog(conflicts: MultiMap<PsiElement, String>, usages: Array<UsageInfo>?): ConflictsDialogBase {
            conflicts.values().mapTo(this.conflicts) { it.replace(Regex("<[^>]+>"), "") }
            return super.prepareConflictsDialog(conflicts, usages)
        }

        private fun checkAndTrack(usages: Array<UsageInfo>) {
            for (element in elements) {
                if (element is PsiDirectory) throw AccessDeniedException("Ordner '${element.name}' würde mit umbenannt – das ist hier nicht möglich.")
                fileOf(element)?.let { pathsBefore.putIfAbsent(it, ctx.sandbox.relativePath(it)) }
            }
            for (usage in usages) {
                (usage.element?.let(::fileOf) ?: usage.virtualFile)?.let { pathsBefore.putIfAbsent(it, ctx.sandbox.relativePath(it)) }
            }
            // Erst alle prüfen, dann anmelden: Eine abgelehnte Umbenennung hinterlässt keine Spuren im Review
            val renamedFiles = elements.filterIsInstance<PsiFile>().associate { it.virtualFile to getNewName(it) }
            for ((vf, rel) in pathsBefore) {
                try {
                    ctx.resolveForWrite(rel)
                    // Benennt die Refaktorierung die Datei mit um (PHP-Klasse → Datei), muss auch der neue Name erlaubt sein
                    val fileName = renamedFiles[vf]
                        ?: (newName + (vf.extension?.let { ".$it" } ?: "")).takeIf { vf.nameWithoutExtension == symbol }
                    if (fileName != null) ctx.resolveForWrite((rel.substringBeforeLast('/', "") + "/" + fileName).removePrefix("/"))
                } catch (e: AccessDeniedException) {
                    throw AccessDeniedException("betroffene Datei '$rel' darf nicht geändert werden (${e.message}).")
                }
            }
            val contents = pathsBefore.map { (vf, rel) -> rel to ToolSupport.document(vf).text }
            contents.forEach { (rel, content) -> ctx.beforeWrite(rel, content) }
        }

        /** Datei auf der Platte (bei eingebettetem Code die umgebende). */
        private fun fileOf(element: PsiElement): VirtualFile? =
            InjectedLanguageManager.getInstance(ctx.project).getTopLevelFile(element)?.virtualFile
    }
}
