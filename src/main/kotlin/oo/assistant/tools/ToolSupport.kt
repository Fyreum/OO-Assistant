package oo.assistant.tools

import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import oo.assistant.sandbox.ToolInputException

/** Gemeinsame Helfer für Tools. Alle Funktionen erwarten eine Read-Action, sofern nicht anders angegeben. */
object ToolSupport {

    const val MAX_FILE_BYTES: Long = 8L * 1024 * 1024

    fun ensureTextFile(file: VirtualFile) {
        if (file.isDirectory) throw ToolInputException("'${file.name}' ist ein Ordner. Nutze list_directory.")
        if (file.fileType.isBinary) throw ToolInputException("'${file.name}' ist eine Binärdatei.")
        if (file.length > MAX_FILE_BYTES) throw ToolInputException("'${file.name}' ist zu groß (${file.length / 1024} KB).")
    }

    /** Liefert das Document (inkl. ungespeicherter Editor-Änderungen). */
    fun document(file: VirtualFile): Document {
        ensureTextFile(file)
        return FileDocumentManager.getInstance().getDocument(file)
            ?: throw ToolInputException("'${file.name}' kann nicht als Text gelesen werden.")
    }

    /**
     * Text einer Datei, ohne dafür ein Document anzulegen – mit denselben Zeilenenden (`\n`), die ein Document liefert.
     * So bleiben Inhalt und Hash gleich, egal ob die Datei gerade geöffnet ist.
     */
    fun text(file: VirtualFile): String =
        FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: StringUtil.convertLineSeparators(VfsUtilCore.loadText(file))

    fun psiFile(project: Project, file: VirtualFile): PsiFile? = PsiManager.getInstance(project).findFile(file)

    /** Formatiert Zeilen [from, to] (1-basiert, inklusive) mit absoluten Zeilennummern. */
    fun numbered(document: Document, from: Int, to: Int): String {
        val sb = StringBuilder()
        val text = document.charsSequence
        for (line in from..to) {
            val idx = line - 1
            if (idx < 0 || idx >= document.lineCount) break
            val start = document.getLineStartOffset(idx)
            val end = document.getLineEndOffset(idx)
            sb.append(line).append('\t').append(text, start, end).append('\n')
        }
        return sb.toString()
    }

    fun lineCount(document: Document): Int = if (document.textLength == 0) 0 else document.lineCount

    /** 1-basierte Zeile eines Offsets. */
    fun line(document: Document, offset: Int): Int = document.getLineNumber(offset.coerceIn(0, document.textLength)) + 1

    fun lineText(document: Document, line1: Int): String {
        val idx = line1 - 1
        if (idx < 0 || idx >= document.lineCount) return ""
        return document.charsSequence.subSequence(document.getLineStartOffset(idx), document.getLineEndOffset(idx)).toString()
    }

    fun truncate(text: String, maxChars: Int, hint: String = "Nutze offset/limit oder spezifischere Abfragen."): String {
        if (text.length <= maxChars) return text
        val cut = text.lastIndexOf('\n', maxChars).takeIf { it > maxChars / 2 } ?: maxChars
        return text.substring(0, cut) + "\n… [gekürzt: ${text.length - cut} weitere Zeichen. $hint]"
    }

    // ------------------------------------------------------------ Outline / Symbole

    data class OutlineNode(
        val name: String,
        val kind: String,
        val startLine: Int,
        val endLine: Int,
        val depth: Int,
        val element: PsiElement?,
        val children: List<OutlineNode>,
    )

    /** Struktur einer Datei aus der Structure View der IDE (sprachunabhängig). */
    fun outline(project: Project, file: VirtualFile, document: Document): List<OutlineNode> {
        val psi = psiFile(project, file) ?: return emptyList()
        val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(psi) as? TreeBasedStructureViewBuilder
            ?: return emptyList()
        val model = builder.createStructureViewModel(null)
        try {
            return model.root.children.mapNotNull { toNode(it, document, 0) }
        } finally {
            model.dispose()
        }
    }

    private fun toNode(element: TreeElement, document: Document, depth: Int): OutlineNode? {
        if (depth > 6) return null
        val value = (element as? StructureViewTreeElement)?.value
        val psi = value as? PsiElement
        val presentation = element.presentation.presentableText ?: return null
        val name = (psi as? PsiNamedElement)?.name ?: presentation.substringBefore('(').trim()
        val range = psi?.takeIf { it.isValid }?.let { rangeWithDoc(it) }
        val start = range?.let { line(document, it.first) } ?: 0
        val end = range?.let { line(document, it.last) } ?: 0
        val kind = psi?.javaClass?.simpleName?.removeSuffix("Impl")?.removeSuffix("Element") ?: "Element"
        val children = element.children.mapNotNull { toNode(it, document, depth + 1) }
        val label = if (presentation.length > name.length && presentation.startsWith(name)) presentation else name
        return OutlineNode(label, kind, start, end, depth, psi, children)
    }

    /** Textbereich eines Elements inkl. direkt vorangehendem Doc-Kommentar. */
    fun rangeWithDoc(element: PsiElement): IntRange {
        val range = element.textRange
        var start = range.startOffset
        val prev = PsiTreeUtil.skipWhitespacesBackward(element)
        if (prev is PsiComment && prev.text.startsWith("/**")) {
            val between = element.prevSibling
            if (between !is PsiWhiteSpace || between.text.count { it == '\n' } <= 1) start = prev.textRange.startOffset
        }
        return start until range.endOffset.coerceAtLeast(start + 1)
    }

    fun renderOutline(nodes: List<OutlineNode>, sb: StringBuilder = StringBuilder()): String {
        for (n in nodes) {
            sb.append("  ".repeat(n.depth)).append(n.name)
            if (n.startLine > 0) sb.append("  [").append(n.startLine).append('-').append(n.endLine).append(']')
            sb.append("  (").append(n.kind).append(")\n")
            renderOutline(n.children, sb)
        }
        return sb.toString()
    }

    /**
     * Sucht ein Symbol über einen Pfad wie `Klasse::methode`, `Klasse.methode`, `Klasse/methode` oder nur `methode`.
     */
    fun findSymbol(nodes: List<OutlineNode>, symbolPath: String): List<OutlineNode> {
        val parts = symbolPath.split("::", "->", ".", "/", "#").map { it.trim().removePrefix("$").removeSuffix("()") }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return emptyList()
        if (parts.size == 1) return flatten(nodes).filter { nameMatches(it, parts[0]) }
        var current = nodes
        var matches: List<OutlineNode> = emptyList()
        for ((i, part) in parts.withIndex()) {
            matches = (if (i == 0) flatten(current) else current).filter { nameMatches(it, part) }
            if (matches.isEmpty()) return emptyList()
            current = matches.flatMap { it.children }
        }
        return matches
    }

    private fun nameMatches(node: OutlineNode, part: String): Boolean {
        val simple = (node.element as? PsiNamedElement)?.name ?: node.name.substringBefore('(').substringBefore(':').trim()
        return simple.equals(part, ignoreCase = false) || simple.removePrefix("$").equals(part, ignoreCase = false)
    }

    fun flatten(nodes: List<OutlineNode>): List<OutlineNode> = nodes.flatMap { listOf(it) + flatten(it.children) }

    // ------------------------------------------------------------ Blockierende IDE-Prozesse

    /**
     * Führt [block] blockierend auf `Dispatchers.IO` unter [indicator] aus (keine Read-Action nötig).
     *
     * Wird die Coroutine abgebrochen (Stopp-Button), wird der Indikator sofort gecancelt, sodass Suche/Analyse
     * abbrechen. `job.invokeOnCompletion` käme zu spät: Der Job ist erst fertig, wenn der blockierende Block endet.
     * Der Thread wird bewusst nicht unterbrochen (Thread.interrupt kann NIO-Kanäle der Index-Speicher schließen).
     * Eine [ProcessCanceledException] infolge des Abbruchs wird als CancellationException weitergereicht.
     */
    suspend fun <T> runWithIndicator(indicator: ProgressIndicator, block: () -> T): T = coroutineScope {
        // UNDISPATCHED: Der Watcher betritt sofort den try-Block – auch bei bereits abgebrochener Coroutine
        // läuft damit das finally und cancelt den Indikator.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                indicator.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                ProgressManager.getInstance().runProcess<T>({ block() }, indicator)
            }
        } catch (e: ProcessCanceledException) {
            ensureActive() // Abbruch durch den Nutzer → CancellationException statt Tool-Fehler
            throw e
        } finally {
            watcher.cancel()
        }
    }
}

/** Ein regulärer Ausdruck hat sein Zeitbudget überschritten (siehe [DeadlineCharSequence]). */
class RegexTimeoutException : RuntimeException("Zeitbudget für den regulären Ausdruck überschritten.")

/**
 * CharSequence-Hülle für das Matching vom Modell gelieferter regulärer Ausdrücke: prüft bei jedem
 * ~1000. Zeichenzugriff die Deadline ([deadlineNanos], absoluter Wert von [System.nanoTime]) sowie
 * Abbruch ([checkCancel]). Katastrophales Backtracking endet so mit [RegexTimeoutException], statt
 * einen Thread (oder gar die IDE) zu blockieren. Nicht thread-sicher – eine Instanz pro Matching-Thread.
 */
class DeadlineCharSequence(
    private val base: CharSequence,
    private val deadlineNanos: Long,
    private val checkCancel: () -> Unit = { ProgressManager.checkCanceled() },
) : CharSequence {
    private var accesses = 0

    override val length: Int get() = base.length

    override fun get(index: Int): Char {
        if ((++accesses and CHECK_MASK) == 0) check()
        return base[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        DeadlineCharSequence(base.subSequence(startIndex, endIndex), deadlineNanos, checkCancel)

    override fun toString(): String = base.toString()

    /** Prüft Abbruch und Deadline sofort (z. B. zwischen zwei Zeilen). */
    fun check() {
        checkCancel()
        if (System.nanoTime() - deadlineNanos > 0) throw RegexTimeoutException()
    }

    companion object {
        private const val CHECK_MASK = 1023

        fun deadlineAfterMillis(millis: Long): Long = System.nanoTime() + millis * 1_000_000
    }
}
