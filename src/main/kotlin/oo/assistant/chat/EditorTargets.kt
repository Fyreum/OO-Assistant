package oo.assistant.chat

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ToolSupport

/** Ziel einer Editor-Aktion: Datei, Cursorzeile und ggf. die Markierung (als Anhang). */
data class CodeTarget(val path: String, val caretLine: Int, val selection: AttachmentRef?)

/** Ermittelt den Code, auf den sich eine Editor-Aktion ohne Markierung bezieht. */
object EditorTargets {

    /**
     * Innerstes mehrzeiliges Element der Struktur-Ansicht (Methode, Funktion, Klasse …) an [line] als Anhang.
     * `null`, wenn die Datei nicht lesbar ist, keine Struktur hat oder das Element sehr groß ist – dann genügen
     * aktive Datei und Cursorzeile (das Modell liest gezielt nach).
     */
    suspend fun enclosingSymbol(project: Project, path: String, line: Int): AttachmentRef? {
        val sandbox = ProjectSandbox.get(project)
        val file = try {
            sandbox.findForRead(path)
        } catch (_: Exception) {
            return null
        }
        val rel = sandbox.relativePath(file)
        val limit = AssistantSettings.get().largeFileLineThreshold * 2
        return try {
            smartReadAction(project) {
                val doc = ToolSupport.document(file)
                val ranges = ToolSupport.flatten(ToolSupport.outline(project, file, doc)).map { it.startLine to it.endLine }
                pick(ranges, line, limit)?.let { (from, to) -> AttachmentRef(rel, from, to) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Innerster Bereich um [line], bevorzugt mehrzeilig; Bereiche über [maxLines] Zeilen zählen nicht. */
    internal fun pick(ranges: List<Pair<Int, Int>>, line: Int, maxLines: Int): Pair<Int, Int>? {
        val containing = ranges.filter { (from, to) -> from > 0 && line in from..to && to - from + 1 <= maxLines }
        return containing.filter { it.second > it.first }.minByOrNull { it.second - it.first }
            ?: containing.minByOrNull { it.second - it.first }
    }
}
