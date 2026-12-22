package oo.assistant.tools.write

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.command.UndoConfirmationPolicy
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.AgentTool
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optArray
import oo.assistant.tools.optBool
import oo.assistant.tools.optInt
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.beforeWrite
import oo.assistant.tools.resolveForWrite
import oo.assistant.tools.schema
import java.nio.file.Files
import java.nio.file.Path

/** Gemeinsame Schreiblogik: Snapshot → Undo-fähige Write-Command-Action → Commit/Save. */
internal object FileWrites {

    /** Gruppen-ID des letzten Laufs; stark gehalten, da der Undo-Merger sie nur per SoftReference kennt. */
    @Volatile
    private var lastUndoGroup: String? = null

    /**
     * Write-Command für Agent-Änderungen. Alle Textänderungen eines Laufs teilen Name und Gruppen-ID und werden
     * von der Plattform zu **einem** Undo-Schritt zusammengeführt: Strg+Z nimmt den Lauf (dateiübergreifend, ohne
     * Rückfrage) zurück, Strg+Y stellt ihn wieder her. Eigene Eingaben des Nutzers zwischendurch bleiben eigene Schritte.
     */
    fun command(ctx: ToolContext, vararg files: PsiFile): WriteCommandAction.Builder {
        val group = undoGroup(ctx.conversationId, ctx.runId)
        return WriteCommandAction.writeCommandAction(ctx.project, *files)
            .withName("OO Assistant: Änderungen aus Lauf #${ctx.runId}")
            .withGroupId(group)
            .withUndoConfirmationPolicy(UndoConfirmationPolicy.DO_NOT_REQUEST_CONFIRMATION)
    }

    /**
     * Dieselbe Gruppen-Instanz für alle Änderungen eines Laufs – auch wenn parallel laufende Sub-Agenten (sie schreiben
     * unter der Laufnummer des Orchestrators) gleichzeitig ihre erste Änderung machen. Laufnummern beginnen in jedem
     * Chat bei 1, daher gehört der Chat zum Schlüssel.
     */
    @Synchronized
    internal fun undoGroup(conversationId: String, runId: Int): String {
        val id = "oo-assistant-run-$conversationId-$runId"
        return lastUndoGroup?.takeIf { it == id } ?: id.also { lastUndoGroup = it }
    }

    suspend fun readText(file: VirtualFile): String = readAction { ToolSupport.document(file).text }

    suspend fun replaceContent(ctx: ToolContext, file: VirtualFile, expectedOld: String, newText: String, commandName: String) {
        val rel = ctx.sandbox.relativePath(file)
        ctx.resolveForWrite(rel)
        ctx.beforeWrite(rel, expectedOld)
        withContext(Dispatchers.EDT) {
            val doc = FileDocumentManager.getInstance().getDocument(file) ?: throw ToolInputException("Datei nicht beschreibbar.")
            if (doc.text != expectedOld) throw ToolInputException("Datei wurde zwischenzeitlich geändert – bitte erneut lesen und Edit wiederholen.")
            if (!doc.isWritable) throw ToolInputException("Datei ist schreibgeschützt.")
            val bounds = diffBounds(expectedOld, newText)
            command(ctx)
                .run<RuntimeException> {
                    doc.replaceString(bounds.first, bounds.second, newText.substring(bounds.first, bounds.third))
                }
            PsiDocumentManager.getInstance(ctx.project).commitDocument(doc)
            FileDocumentManager.getInstance().saveDocument(doc)
        }
    }

    suspend fun createFile(ctx: ToolContext, path: Path, content: String): VirtualFile {
        val rel = ctx.sandbox.policy().relative(path)
        ctx.beforeWrite(rel, null)
        return withContext(Dispatchers.EDT) {
            var created: VirtualFile? = null
            command(ctx)
                .run<java.io.IOException> {
                    val parent = VfsUtil.createDirectoryIfMissing(path.parent.toString().replace('\\', '/'))
                        ?: throw ToolInputException("Ordner kann nicht angelegt werden: ${path.parent}")
                    val file = parent.createChildData(this, path.fileName.toString())
                    val doc = FileDocumentManager.getInstance().getDocument(file)
                    if (doc != null) doc.setText(content.replace("\r\n", "\n")) else VfsUtil.saveText(file, content)
                    created = file
                }
            val file = created!!
            FileDocumentManager.getInstance().getDocument(file)?.let {
                PsiDocumentManager.getInstance(ctx.project).commitDocument(it)
                FileDocumentManager.getInstance().saveDocument(it)
            }
            file
        }
    }

    /** (start, oldEnd, newEnd) des minimal geänderten Bereichs. */
    fun diffBounds(old: String, new: String): Triple<Int, Int, Int> {
        var start = 0
        val max = minOf(old.length, new.length)
        while (start < max && old[start] == new[start]) start++
        var oldEnd = old.length
        var newEnd = new.length
        while (oldEnd > start && newEnd > start && old[oldEnd - 1] == new[newEnd - 1]) {
            oldEnd--; newEnd--
        }
        return Triple(start, oldEnd, newEnd)
    }

    /** Nummerierter Ausschnitt um den geänderten Bereich (neue Zeilennummern). */
    fun snippet(newText: String, firstOffset: Int, lastOffset: Int, context: Int = 5): String {
        val lines = newText.split('\n')
        val firstLine = TextEdits.lineOf(newText, firstOffset)
        val lastLine = TextEdits.lineOf(newText, lastOffset.coerceAtLeast(firstOffset))
        val from = (firstLine - context).coerceAtLeast(1)
        val to = (lastLine + context).coerceAtMost(lines.size)
        val sb = StringBuilder()
        fun append(range: IntRange) = range.forEach { sb.append(it).append('\t').append(lines[it - 1]).append('\n') }
        if (to - from > 80) {
            append(from until from + 40)
            sb.append("… (${to - from - 60} Zeilen ausgelassen)\n")
            append((to - 19)..to)
        } else {
            append(from..to)
        }
        return sb.toString()
    }

    fun lineShiftNote(old: String, new: String, firstOffset: Int): String {
        val delta = new.count { it == '\n' } - old.count { it == '\n' }
        if (delta == 0) return ""
        val line = TextEdits.lineOf(new, firstOffset)
        return " Zeilen nach $line verschieben sich um ${if (delta > 0) "+" else ""}$delta."
    }
}

class EditFileTool : AgentTool {
    override val name = "edit_file"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = """
        Edits an existing file by exact search & replace. Each old_text must match exactly once (incl. indentation),
        unless replace_all is true. Include enough surrounding lines to make it unique. You do NOT need to read the
        whole file - the changed region is returned with new line numbers. Prefer this over write_file.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        array(
            "edits", "List of replacements, applied in order.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("old_text") { put("type", "string"); put("description", "Exact existing text.") }
                    putJsonObject("new_text") { put("type", "string"); put("description", "Replacement text.") }
                    putJsonObject("replace_all") { put("type", "boolean"); put("description", "Replace every occurrence.") }
                }
                put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("old_text"), kotlinx.serialization.json.JsonPrimitive("new_text"))))
            },
        )
    }
    override fun describeCall(args: JsonObject) = "${args.optString("path")} (${args.optArray("edits")?.size ?: 0} Änderung(en))"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val path = args.reqString("path")
        ctx.resolveForWrite(path)
        val file = ctx.sandbox.findForRead(path)
        val edits = args.optArray("edits")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            TextEdits.Edit(o.optString("old_text") ?: "", o.optString("new_text") ?: "", o.optBool("replace_all") == true)
        } ?: throw ToolInputException("Parameter 'edits' fehlt.")
        val old = FileWrites.readText(file)
        val outcome = TextEdits.apply(old, edits)
        FileWrites.replaceContent(ctx, file, old, outcome.text, "OO Assistant: ${file.name} bearbeiten")
        val rel = ctx.sandbox.relativePath(file)
        val text = buildString {
            append("OK: $rel – ${outcome.replacements} Ersetzung(en).")
            append(FileWrites.lineShiftNote(old, outcome.text, outcome.firstChangedOffset))
            append('\n')
            outcome.notes.forEach { append("Hinweis: ").append(it).append('\n') }
            append(FileWrites.snippet(outcome.text, outcome.firstChangedOffset, outcome.lastChangedOffset))
        }
        return ToolResult(text, summary = "${outcome.replacements} Ersetzung(en)")
    }
}

class ReplaceSymbolTool : AgentTool {
    override val name = "replace_symbol"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = """
        Replaces a complete code element (method, function, class, property - incl. its doc comment) with new code.
        Symbol syntax like read_symbol ("ClassName::method"). new_code must contain the full element incl. doc comment
        and correct indentation. Ideal for large files.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        string("symbol", "Symbol path, e.g. 'InvoiceService::approve'.")
        string("new_code", "Complete new code for the element.")
    }
    override fun describeCall(args: JsonObject) = "${args.optString("path")} › ${args.optString("symbol")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val path = args.reqString("path")
        ctx.resolveForWrite(path)
        val file = ctx.sandbox.findForRead(path)
        val symbol = args.reqString("symbol")
        val newCode = args.reqString("new_code").replace("\r\n", "\n")
        val (old, range) = smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val matches = ToolSupport.findSymbol(ToolSupport.outline(ctx.project, file, doc), symbol).filter { it.element != null }
            when {
                matches.isEmpty() -> throw ToolInputException("Symbol '$symbol' nicht gefunden. get_file_structure nutzen.")
                matches.size > 1 -> throw ToolInputException("Symbol '$symbol' ist mehrdeutig (${matches.size} Treffer, Zeilen ${matches.joinToString { it.startLine.toString() }}). Pfad präzisieren.")
            }
            val r = ToolSupport.rangeWithDoc(matches[0].element!!)
            // auf ganze Zeilen erweitern
            val startLine = doc.getLineNumber(r.first)
            val endLine = doc.getLineNumber(r.last)
            doc.text to (doc.getLineStartOffset(startLine) until doc.getLineEndOffset(endLine))
        }
        val replacement = newCode.trimEnd('\n')
        val newText = old.substring(0, range.first) + replacement + old.substring(range.last + 1)
        FileWrites.replaceContent(ctx, file, old, newText, "OO Assistant: $symbol ersetzen")
        val text = "OK: $symbol in ${ctx.sandbox.relativePath(file)} ersetzt." +
            FileWrites.lineShiftNote(old, newText, range.first) + "\n" +
            FileWrites.snippet(newText, range.first, range.first + replacement.length, context = 2)
        return ToolResult(text, summary = "ersetzt")
    }
}

class InsertCodeTool : AgentTool {
    override val name = "insert_code"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = """
        Inserts new code into an existing file at a structural anchor without needing the whole file:
        after_symbol / before_symbol (e.g. add a method after 'Class::method'), end_of_symbol (before the closing
        line of a class/function body), after_line (after a given line number), end_of_file, start_of_file.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        string("code", "Code to insert (with correct indentation).")
        enum("anchor", "Where to insert.", listOf("after_symbol", "before_symbol", "end_of_symbol", "after_line", "end_of_file", "start_of_file"), required = true)
        string("symbol", "Symbol path for *_symbol anchors.", required = false)
        integer("line", "Line number for after_line.")
    }
    override fun describeCall(args: JsonObject) = "${args.optString("path")} @ ${args.optString("anchor")} ${args.optString("symbol") ?: args.optInt("line") ?: ""}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val path = args.reqString("path")
        ctx.resolveForWrite(path)
        val file = ctx.sandbox.findForRead(path)
        val code = args.reqString("code").replace("\r\n", "\n").trimEnd('\n') + "\n"
        val anchor = args.reqString("anchor")
        val (old, offset) = smartReadAction(ctx.project) {
            val doc = ToolSupport.document(file)
            val text = doc.text
            fun symbolRange(): IntRange {
                val symbol = args.optString("symbol") ?: throw ToolInputException("Parameter 'symbol' fehlt für $anchor.")
                val matches = ToolSupport.findSymbol(ToolSupport.outline(ctx.project, file, doc), symbol).filter { it.element != null }
                if (matches.size != 1) throw ToolInputException("Symbol '$symbol' ${if (matches.isEmpty()) "nicht gefunden" else "mehrdeutig"}.")
                return ToolSupport.rangeWithDoc(matches[0].element!!)
            }
            val off = when (anchor) {
                "start_of_file" -> 0
                "end_of_file" -> text.length
                "after_line" -> {
                    val line = args.optInt("line") ?: throw ToolInputException("Parameter 'line' fehlt.")
                    if (line < 0 || line > doc.lineCount) throw ToolInputException("Zeile $line existiert nicht.")
                    if (line == 0) 0 else (doc.getLineEndOffset(line - 1) + 1).coerceAtMost(text.length)
                }
                "before_symbol" -> doc.getLineStartOffset(doc.getLineNumber(symbolRange().first))
                "after_symbol" -> (doc.getLineEndOffset(doc.getLineNumber(symbolRange().last)) + 1).coerceAtMost(text.length)
                "end_of_symbol" -> doc.getLineStartOffset(doc.getLineNumber(symbolRange().last))
                else -> throw ToolInputException("Unbekannter anchor '$anchor'.")
            }
            text to off
        }
        var insert = code
        if (offset == old.length && old.isNotEmpty() && !old.endsWith("\n")) insert = "\n" + insert
        if (anchor == "after_symbol" || anchor == "before_symbol") insert = if (anchor == "after_symbol") "\n" + insert else insert + "\n"
        val newText = old.substring(0, offset) + insert + old.substring(offset)
        FileWrites.replaceContent(ctx, file, old, newText, "OO Assistant: Code einfügen")
        val text = "OK: ${insert.count { it == '\n' }} Zeile(n) in ${ctx.sandbox.relativePath(file)} eingefügt." +
            FileWrites.lineShiftNote(old, newText, offset) + "\n" + FileWrites.snippet(newText, offset, offset + insert.length, context = 2)
        return ToolResult(text, summary = "eingefügt")
    }
}

class WriteFileTool : AgentTool {
    override val name = "write_file"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = """
        Creates a new file (folders are created as needed) or overwrites a SMALL existing file completely.
        Overwriting existing files larger than the large-file threshold is rejected - use edit_file / replace_symbol.
    """.trimIndent()
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        string("content", "Complete file content.")
    }
    override fun describeCall(args: JsonObject) = args.optString("path").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val target = ctx.resolveForWrite(args.reqString("path"))
        val content = args.reqString("content").replace("\r\n", "\n")
        val rel = ctx.sandbox.policy().relative(target)
        val existing = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target) }
        if (existing == null) {
            if (withContext(Dispatchers.IO) { Files.isDirectory(target) }) throw ToolInputException("'$rel' ist ein Ordner.")
            FileWrites.createFile(ctx, target, content)
            return ToolResult("OK: $rel erstellt (${content.count { it == '\n' } + 1} Zeilen).", summary = "erstellt")
        }
        val old = FileWrites.readText(existing)
        val lines = old.count { it == '\n' } + 1
        if (lines > ctx.settings.largeFileLineThreshold) {
            throw ToolInputException("$rel hat $lines Zeilen – vollständiges Überschreiben großer Dateien ist gesperrt. edit_file, replace_symbol oder insert_code nutzen.")
        }
        FileWrites.replaceContent(ctx, existing, old, content, "OO Assistant: $rel schreiben")
        return ToolResult("OK: $rel überschrieben (${content.count { it == '\n' } + 1} Zeilen).", summary = "überschrieben")
    }
}

class DeleteFileTool : AgentTool {
    override val name = "delete_file"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val destructive = true
    override val description = "Deletes a text file from the project (can be restored in the review)."
    override val inputSchema = schema { string("path", "File path relative to the project root.") }
    override fun describeCall(args: JsonObject) = args.optString("path").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val path = args.reqString("path")
        ctx.resolveForWrite(path)
        val file = ctx.sandbox.findForRead(path)
        val rel = ctx.sandbox.relativePath(file)
        if (file.isDirectory) throw ToolInputException("Ordner können nicht gelöscht werden – Dateien einzeln löschen.")
        val content = FileWrites.readText(file)
        if (ctx.settings.confirmDestructiveTools && !ctx.confirm("Der Agent möchte '$rel' löschen. Erlauben?")) {
            return ToolResult.error("Der Nutzer hat das Löschen von '$rel' abgelehnt.")
        }
        ctx.beforeWrite(rel, content)
        withContext(Dispatchers.EDT) {
            FileWrites.command(ctx)
                .run<java.io.IOException> { file.delete(this) }
        }
        return ToolResult("OK: $rel gelöscht.", summary = "gelöscht")
    }
}

class MoveFileTool : AgentTool {
    override val name = "move_file"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val destructive = true
    override val description = "Moves or renames a text file within the project (plain file move, no refactoring of references)."
    override val inputSchema = schema {
        string("from", "Current path relative to the project root.")
        string("to", "New path relative to the project root.")
    }
    override fun describeCall(args: JsonObject) = "${args.optString("from")} → ${args.optString("to")}"

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val fromPath = args.reqString("from")
        ctx.resolveForWrite(fromPath)
        val file = ctx.sandbox.findForRead(fromPath)
        val target = ctx.resolveForWrite(args.reqString("to"))
        if (file.isDirectory) throw ToolInputException("Nur Dateien können verschoben werden.")
        if (withContext(Dispatchers.IO) { Files.exists(target) }) throw ToolInputException("Ziel existiert bereits.")
        val fromRel = ctx.sandbox.relativePath(file)
        val toRel = ctx.sandbox.policy().relative(target)
        if (ctx.settings.confirmDestructiveTools && !ctx.confirm("Der Agent möchte '$fromRel' nach '$toRel' verschieben. Erlauben?")) {
            return ToolResult.error("Der Nutzer hat das Verschieben abgelehnt.")
        }
        val content = FileWrites.readText(file)
        ctx.beforeWrite(fromRel, content)
        ctx.beforeWrite(toRel, null)
        withContext(Dispatchers.EDT) {
            FileDocumentManager.getInstance().getDocument(file)?.let { FileDocumentManager.getInstance().saveDocument(it) }
            FileWrites.command(ctx)
                .run<java.io.IOException> {
                    val parent = VfsUtil.createDirectoryIfMissing(target.parent.toString().replace('\\', '/'))
                        ?: throw ToolInputException("Zielordner kann nicht angelegt werden.")
                    if (file.parent != parent) file.move(this, parent)
                    val newName = target.fileName.toString()
                    if (file.name != newName) file.rename(this, newName)
                }
        }
        return ToolResult("OK: $fromRel → $toRel verschoben. Referenzen wurden nicht angepasst.", summary = "verschoben")
    }
}

class ReformatCodeTool : AgentTool {
    override val name = "reformat_code"
    override val access = ToolAccess.WRITE
    override val scopedWrites = true
    override val description = "Reformats a file (or a line range) according to the project's code style settings."
    override val inputSchema = schema {
        string("path", "File path relative to the project root.")
        integer("start_line", "First line (optional).")
        integer("end_line", "Last line (optional).")
    }
    override fun describeCall(args: JsonObject) = args.optString("path").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val path = args.reqString("path")
        ctx.resolveForWrite(path)
        val file = ctx.sandbox.findForRead(path)
        val rel = ctx.sandbox.relativePath(file)
        val old = FileWrites.readText(file)
        ctx.beforeWrite(rel, old)
        val startLine = args.optInt("start_line")
        val endLine = args.optInt("end_line")
        withContext(Dispatchers.EDT) {
            val doc = FileDocumentManager.getInstance().getDocument(file) ?: throw ToolInputException("Datei nicht lesbar.")
            val psi = PsiDocumentManager.getInstance(ctx.project).getPsiFile(doc) ?: throw ToolInputException("Keine PSI für $rel.")
            val start = startLine?.let { doc.getLineStartOffset((it - 1).coerceIn(0, doc.lineCount - 1)) } ?: 0
            val end = endLine?.let { doc.getLineEndOffset((it - 1).coerceIn(0, doc.lineCount - 1)) } ?: doc.textLength
            FileWrites.command(ctx, psi)
                .run<RuntimeException> {
                    PsiDocumentManager.getInstance(ctx.project).commitDocument(doc)
                    CodeStyleManager.getInstance(ctx.project).reformatText(psi, start, end)
                }
            PsiDocumentManager.getInstance(ctx.project).commitDocument(doc)
            FileDocumentManager.getInstance().saveDocument(doc)
        }
        val new = FileWrites.readText(file)
        return ToolResult(if (new == old) "$rel war bereits korrekt formatiert." else "OK: $rel formatiert.", summary = "formatiert")
    }
}
