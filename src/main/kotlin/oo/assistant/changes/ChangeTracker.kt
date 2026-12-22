package oo.assistant.changes

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.history.LocalHistory
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import oo.assistant.sandbox.ProjectSandbox
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList

@Serializable
data class FileSnapshot(
    /** Pfad relativ zum Projekt-Root. */
    val path: String,
    /** Existierte die Datei vor der ersten Agent-Änderung? */
    val existed: Boolean,
    /** Inhalt vor der ersten (noch nicht reviewten) Agent-Änderung. */
    val original: String?,
    val runIds: Set<Int> = emptySet(),
    val conversationId: String? = null,
    /** Sub-Agenten, die die Datei geändert haben (leer = nur der Haupt-Agent). */
    val authors: Set<String> = emptySet(),
)

@Serializable
private data class PendingState(val snapshots: List<FileSnapshot>)

enum class ChangeKind(val label: String) { ADDED("neu"), MODIFIED("geändert"), DELETED("gelöscht") }

data class PendingChange(
    val snapshot: FileSnapshot,
    val current: String?,
    val kind: ChangeKind,
    val added: Int,
    val removed: Int,
) {
    val path: String get() = snapshot.path
}

/**
 * Verfolgt alle Agent-Änderungen. Vor dem ersten Schreibzugriff auf eine Datei wird der
 * Originalzustand gesichert; nach dem Lauf kann der Nutzer pro Datei oder pro Abschnitt
 * annehmen oder verwerfen. Offene Reviews überleben einen IDE-Neustart.
 */
@Service(Service.Level.PROJECT)
class ChangeTracker(private val project: Project, private val scope: CoroutineScope) {

    private val pending = LinkedHashMap<String, FileSnapshot>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    /** Läufe mit Local-History-Marke: Chat und Laufnummer (die Nummern beginnen in jedem Chat bei 1). */
    private val labeledRuns = HashSet<Pair<String?, Int>>()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    init {
        load()
    }

    // ----------------------------------------------------------- Aufzeichnen

    /**
     * Muss vor jeder Änderung an [relPath] aufgerufen werden. [currentContent] = null, wenn Datei nicht existiert.
     * [historyLabel] ersetzt die Local-History-Marke „vor Lauf #n“ (z. B. für Inline-Bearbeitungen im Editor).
     */
    @Synchronized
    fun beforeChange(
        relPath: String,
        currentContent: String?,
        runId: Int,
        conversationId: String?,
        historyLabel: String? = null,
        /** Sub-Agent, der die Änderung vornimmt (Anzeige im Review). */
        author: String? = null,
    ) {
        val key = normalize(relPath)
        if (historyLabel != null) {
            runCatching { LocalHistory.getInstance().putSystemLabel(project, historyLabel) }
        } else if (labeledRuns.add(conversationId to runId)) {
            runCatching { LocalHistory.getInstance().putSystemLabel(project, "OO Assistant: vor Lauf #$runId") }
        }
        val existing = pending[key]
        if (existing != null) {
            val updated = existing.copy(runIds = existing.runIds + runId, authors = existing.authors + listOfNotNull(author))
            if (updated != existing) pending[key] = updated
            return
        }
        pending[key] = FileSnapshot(key, currentContent != null, currentContent, setOf(runId), conversationId, setOfNotNull(author))
    }

    /** Nach Abschluss eines Laufs: unveränderte Einträge entfernen, speichern, UI informieren. */
    suspend fun finishRun() {
        pruneUnchanged()
        save()
        fireChanged()
    }

    // ----------------------------------------------------------- Abfragen

    suspend fun pendingChanges(): List<PendingChange> {
        val snapshots = synchronized(this) { pending.values.toList() }
        return snapshots.mapNotNull { snap ->
            val current = currentContent(snap.path)
            if (snap.existed == (current != null) && snap.original == current) return@mapNotNull null
            val kind = when {
                !snap.existed -> ChangeKind.ADDED
                current == null -> ChangeKind.DELETED
                else -> ChangeKind.MODIFIED
            }
            val (added, removed) = countLines(snap.original.orEmpty(), current.orEmpty())
            PendingChange(snap, current, kind, added, removed)
        }
    }

    @Synchronized
    fun hasPending(): Boolean = pending.isNotEmpty()

    @Synchronized
    fun snapshot(relPath: String): FileSnapshot? = pending[normalize(relPath)]

    fun hunks(original: String, current: String): List<LineHunks.Hunk> =
        ComparisonManager.getInstance().compareLines(original, current, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE)
            .map { LineHunks.Hunk(it.startLine1, it.endLine1, it.startLine2, it.endLine2) }

    // ----------------------------------------------------------- Review-Aktionen

    suspend fun acceptFile(relPath: String) {
        synchronized(this) { pending.remove(normalize(relPath)) }
        save(); fireChanged()
    }

    suspend fun acceptAll() {
        synchronized(this) { pending.clear() }
        save(); fireChanged()
    }

    suspend fun rejectFile(relPath: String) {
        val snap = synchronized(this) { pending[normalize(relPath)] } ?: return
        restore(snap)
        synchronized(this) { pending.remove(snap.path) }
        save(); fireChanged()
    }

    suspend fun rejectAll() {
        val all = synchronized(this) { pending.values.toList() }
        for (snap in all) restore(snap)
        synchronized(this) { pending.clear() }
        save(); fireChanged()
    }

    /** Hunk übernehmen: Original wird an dieser Stelle auf den aktuellen Stand gesetzt. */
    suspend fun acceptHunk(relPath: String, hunk: LineHunks.Hunk) {
        val key = normalize(relPath)
        val current = currentContent(key) ?: return
        synchronized(this) {
            val snap = pending[key] ?: return
            val original = snap.original ?: return
            val updated = LineHunks.replaceLines(original, hunk.start1, hunk.end1, current, hunk.start2, hunk.end2)
            pending[key] = snap.copy(original = updated)
        }
        pruneUnchanged(); save(); fireChanged()
    }

    /**
     * Alle Abschnitte übernehmen, die die Zeilen [fromLine] bis [toLine] (0-basiert, aktueller Stand) berühren –
     * z. B. eine im Editor angenommene Inline-Bearbeitung, ohne andere offene Änderungen derselben Datei.
     */
    suspend fun acceptLines(relPath: String, fromLine: Int, toLine: Int) {
        val key = normalize(relPath)
        val current = currentContent(key) ?: return
        synchronized(this) {
            val snap = pending[key] ?: return
            val original = snap.original ?: return
            // Von hinten nach vorn, damit die Zeilennummern der übrigen Abschnitte im Original gültig bleiben
            val touched = hunks(original, current)
                .filter { it.start2 <= toLine && maxOf(it.end2, it.start2 + 1) > fromLine }
                .sortedByDescending { it.start1 }
            if (touched.isEmpty()) return@synchronized
            var updated: String = original
            for (hunk in touched) updated = LineHunks.replaceLines(updated, hunk.start1, hunk.end1, current, hunk.start2, hunk.end2)
            pending[key] = snap.copy(original = updated)
        }
        pruneUnchanged(); save(); fireChanged()
    }

    /**
     * Setzt die Basis („Vor dem Agenten“ inkl. bereits übernommener Abschnitte) direkt – z. B. wenn im Diff-Viewer
     * ein Abschnitt per ✓ in die linke Seite übernommen wurde. Eine neue Datei gilt ab nicht-leerer Basis als existent,
     * damit „Verwerfen“ danach den übernommenen Teil wiederherstellt statt die Datei zu löschen.
     */
    fun updateBaseline(relPath: String, text: String) {
        val key = normalize(relPath)
        synchronized(this) {
            val snap = pending[key] ?: return
            if (snap.original.orEmpty() == text && (snap.existed || text.isEmpty())) return
            pending[key] = snap.copy(original = text, existed = snap.existed || text.isNotEmpty())
        }
        refreshAsync()
    }

    /** Hunk verwerfen: aktuelle Datei wird an dieser Stelle auf das Original zurückgesetzt. */
    suspend fun rejectHunk(relPath: String, hunk: LineHunks.Hunk) {
        val key = normalize(relPath)
        val snap = synchronized(this) { pending[key] } ?: return
        val original = snap.original.orEmpty()
        val file = findFile(key) ?: return
        withContext(Dispatchers.EDT) {
            val doc = FileDocumentManager.getInstance().getDocument(file) ?: return@withContext
            val updated = LineHunks.replaceLines(doc.text, hunk.start2, hunk.end2, original, hunk.start1, hunk.end1)
            write("OO Assistant: Abschnitt verwerfen") { doc.setText(updated) }
            commitAndSave(doc)
        }
        pruneUnchanged(); save(); fireChanged()
    }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    // ----------------------------------------------------------- intern

    private suspend fun restore(snap: FileSnapshot) {
        val path = ProjectSandbox.get(project).projectPath(snap.path) ?: run {
            LOG.warn("Review-Eintrag mit Pfad außerhalb des Projekts ignoriert: ${snap.path}")
            return
        }
        withContext(Dispatchers.EDT) {
            val existing = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            write("OO Assistant: Änderung verwerfen") {
                if (!snap.existed) {
                    existing?.delete(this@ChangeTracker)
                } else {
                    val file = existing ?: run {
                        val parent = VfsUtil.createDirectoryIfMissing(path.parent.toString().replace('\\', '/'))
                            ?: error("Ordner ${path.parent} kann nicht angelegt werden")
                        parent.createChildData(this@ChangeTracker, path.fileName.toString())
                    }
                    val doc = FileDocumentManager.getInstance().getDocument(file)
                    if (doc != null) doc.setText(snap.original.orEmpty()) else VfsUtil.saveText(file, snap.original.orEmpty())
                }
            }
            existing?.takeIf { it.isValid }?.let { FileDocumentManager.getInstance().getDocument(it) }?.let { commitAndSave(it) }
        }
    }

    private fun write(name: String, action: () -> Unit) {
        WriteCommandAction.writeCommandAction(project).withName(name).run<RuntimeException> { action() }
    }

    private fun commitAndSave(doc: Document) {
        PsiDocumentManager.getInstance(project).commitDocument(doc)
        FileDocumentManager.getInstance().saveDocument(doc)
    }

    private suspend fun pruneUnchanged() {
        val snapshots = synchronized(this) { pending.values.toList() }
        val unchanged = snapshots.filter { snap ->
            val current = currentContent(snap.path)
            snap.existed == (current != null) && snap.original == current
        }
        if (unchanged.isNotEmpty()) synchronized(this) { unchanged.forEach { pending.remove(it.path) } }
    }

    private fun findFile(relPath: String): VirtualFile? {
        val path = ProjectSandbox.get(project).projectPath(relPath) ?: return null
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
    }

    /** Aktueller Inhalt einer Projektdatei (ungespeicherte Änderungen eingeschlossen); `null` = existiert nicht. */
    suspend fun currentContent(relPath: String): String? {
        val file = withContext(Dispatchers.IO) { findFile(relPath) }?.takeIf { it.isValid && !it.isDirectory } ?: return null
        return readAction { FileDocumentManager.getInstance().getDocument(file)?.text }
    }

    /** Hinzugefügte und entfernte Zeilen zwischen [a] und [b]. */
    fun countLines(a: String, b: String): Pair<Int, Int> = try {
        val fragments = ComparisonManager.getInstance().compareLines(a, b, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE)
        fragments.sumOf { it.endLine2 - it.startLine2 } to fragments.sumOf { it.endLine1 - it.startLine1 }
    } catch (_: Exception) {
        LineHunks.lineCount(b) to LineHunks.lineCount(a)
    }

    private fun fireChanged() {
        listeners.forEach { runCatching { it() } }
    }

    private fun normalize(rel: String) = rel.replace('\\', '/').trim('/')

    private fun storageFile(): Path =
        Path.of(PathManager.getSystemPath(), "oo-assistant", project.locationHash, "pending-review.json")

    private fun load() {
        try {
            val file = storageFile()
            if (!Files.exists(file)) return
            val state = json.decodeFromString<PendingState>(Files.readString(file))
            synchronized(this) { state.snapshots.forEach { pending[it.path] = it } }
        } catch (e: Exception) {
            LOG.warn("Offene Reviews konnten nicht geladen werden", e)
        }
    }

    private suspend fun save() = withContext(Dispatchers.IO) {
        try {
            val file = storageFile()
            Files.createDirectories(file.parent)
            val snapshots = synchronized(this@ChangeTracker) { pending.values.toList() }
            if (snapshots.isEmpty()) {
                Files.deleteIfExists(file)
                return@withContext
            }
            val tmp = file.resolveSibling("pending-review.json.tmp")
            Files.writeString(tmp, json.encodeToString(PendingState(snapshots)))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            LOG.warn("Offene Reviews konnten nicht gespeichert werden", e)
        }
    }

    fun refreshAsync() {
        scope.launch { pruneUnchanged(); save(); fireChanged() }
    }

    companion object {
        private val LOG = logger<ChangeTracker>()
        fun get(project: Project): ChangeTracker = project.service()
    }
}
