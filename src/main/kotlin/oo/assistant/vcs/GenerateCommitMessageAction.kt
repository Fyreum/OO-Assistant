package oo.assistant.vcs

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.runBlockingCancellable
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.vcs.branch.BranchStateProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import oo.assistant.agent.Prompts
import oo.assistant.agent.RulesLoader
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.LlmException
import oo.assistant.llm.UtilityRequest
import oo.assistant.sandbox.PathPolicy
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.AssistantSettings
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Commit-Message aus dem Diff der ausgewählten Änderungen erzeugen (kleines Modell, Streaming ins Feld).
 * Dateien auf der Deny-List werden nur mit Namen erwähnt, nie mit Inhalt; Dateien außerhalb des
 * Projekts (weitere VCS-Roots) nur mit Dateinamen.
 */
class GenerateCommitMessageAction : DumbAwareAction("Commit-Message erzeugen (OO Assistant)", "Commit-Message aus den ausgewählten Änderungen erzeugen", AllIcons.Actions.Lightning) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(VcsDataKeys.COMMIT_MESSAGE_DOCUMENT) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val document = e.getData(VcsDataKeys.COMMIT_MESSAGE_DOCUMENT) ?: return
        val changes: List<Change> = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)?.getIncludedChanges()
            ?: e.getData(VcsDataKeys.CHANGES)?.toList()
            ?: emptyList()
        if (changes.isEmpty()) {
            notify(project, "Keine Änderungen ausgewählt.", NotificationType.WARNING)
            return
        }
        ProgressManager.getInstance().run(object : com.intellij.openapi.progress.Task.Backgroundable(project, "Commit-Message wird erzeugt…", true) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                runBlockingCancellable { generate(project, document, changes) }
            }

            override fun onThrowable(error: Throwable) {
                notify(project, "Commit-Message konnte nicht erzeugt werden: ${error.message}", NotificationType.ERROR)
            }
        })
    }

    private suspend fun generate(project: Project, document: Document, changes: List<Change>) {
        val settings = AssistantSettings.get()
        val diff = DiffCollector.collect(project, changes, listOutsideFiles = true, maxLinesPerFile = DiffCollector.SUMMARY_LINES)
        val rules = RulesLoader.load(project).text
        val branch = currentBranch(project, changes)
        val model = settings.smallModel?.takeIf { it.isNotBlank() } ?: settings.chatModel.orEmpty()
        if (model.isBlank()) throw IllegalStateException("Kein Modell konfiguriert.")
        val system = Prompts.commitMessage(settings.commitLanguage.orEmpty(), settings.commitConvention.orEmpty(), rules, branch)
        val body = UtilityRequest.body(model, system, diff, MAX_TOKENS, reasoning = false)
        val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
        val field = CommitMessageField(project, document)
        try {
            val buffer = StringBuilder()
            var lastUpdate = 0L
            val result = client.streamChat(body) { delta ->
                buffer.append(delta)
                val now = System.currentTimeMillis()
                if (now - lastUpdate > 80) {
                    lastUpdate = now
                    val snapshot = clean(buffer.toString())
                    ApplicationManager.getApplication().invokeLater { field.show(snapshot) }
                }
            }
            val message = clean(result.content)
            if (result.finishReason == "length") throw LlmException("Antwort am Ausgabelimit abgeschnitten.")
            if (message.isEmpty()) throw LlmException("Das Modell hat eine leere Antwort geliefert.")
            withContext(Dispatchers.EDT) { field.finish(message) }
        } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.EDT) { field.restore() }
            throw e
        }
    }

    /** Aktueller Branch des Repositorys der ersten Änderung (VCS-unabhängig, z. B. für Ticketnummern); null, wenn unbekannt. */
    private fun currentBranch(project: Project, changes: List<Change>): String? {
        val path = changes.firstNotNullOfOrNull { (it.afterRevision ?: it.beforeRevision)?.file } ?: return null
        return try {
            BranchStateProvider.EP_NAME.getExtensionList(project).firstNotNullOfOrNull { it.getCurrentBranch(path)?.branchName }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun clean(text: String) = text.trim().removePrefix("```").removeSuffix("```").trim()

    private fun notify(project: Project, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("OO Assistant").createNotification(text, type).notify(project)
    }

    private companion object {
        /** Großzügig: Reasoning-Modelle verbrauchen einen Teil davon, bevor die Nachricht kommt. */
        const val MAX_TOKENS = 8_000
    }
}

/**
 * Nachrichtenfeld während der Erzeugung (nur im EDT). Der Text des Nutzers wird erst durch die ersten Zeichen der Antwort
 * ersetzt und kommt zurück, wenn die Erzeugung scheitert oder abgebrochen wird.
 */
internal class CommitMessageField(private val project: Project, private val document: Document) {
    private var original: String? = null
    private var closed = false

    /** Zwischenstand; nach [finish] bzw. [restore] ohne Wirkung (verspätete Aktualisierungen). */
    fun show(text: String) {
        if (closed || text.isEmpty()) return
        if (original == null) original = document.text
        write(text)
    }

    fun finish(text: String) {
        show(text)
        closed = true
    }

    fun restore() {
        if (closed) return
        closed = true
        original?.let(::write)
    }

    /** Alle Schreibzugriffe bilden einen Undo-Schritt (gemeinsame Gruppe). */
    private fun write(text: String) = CommandProcessor.getInstance().executeCommand(project, {
        ApplicationManager.getApplication().runWriteAction { document.setText(text) }
    }, "Commit-Message", this)
}

/** Baut den Diff für die Commit-Message: Deny-List beachten, große Diffs kürzen. */
object DiffCollector {
    private const val MAX_TOTAL_CHARS = 60_000
    /** Geänderte Zeilen pro Datei für Zusammenfassungen (Commit-Message, PR-Beschreibung): Hier zählt der Überblick. */
    const val SUMMARY_LINES = 250
    /** Für Prüfungen und Agent-Tools: möglichst vollständig. */
    private const val REVIEW_LINES = 1_500
    private val GENERATED = Regex("(composer\\.lock|package-lock\\.json|yarn\\.lock|pnpm-lock\\.yaml|\\.min\\.(js|css)|\\.map)$", RegexOption.IGNORE_CASE)

    /**
     * @param listOutsideFiles Dateien außerhalb des Projekts (weitere VCS-Roots) nur mit Dateinamen
     *   nennen (für vom Nutzer ausgelöste Commit-Messages); false = komplett weglassen (Agent-Tools).
     */
    suspend fun collect(
        project: Project,
        changes: List<Change>,
        listOutsideFiles: Boolean = false,
        maxLinesPerFile: Int = REVIEW_LINES,
    ): String = withContext(Dispatchers.IO) {
        val sandbox = ProjectSandbox.get(project)
        val policy = sandbox.policy()
        val sb = StringBuilder()
        val stats = StringBuilder("Geänderte Dateien:\n")
        for (change in changes.sortedBy { pathOf(it) }) {
            val nio = nioPathOf(change) ?: continue
            val type = change.type.name.lowercase()
            if (!policy.isInsideRoot(nio)) {
                if (listOutsideFiles) stats.append("- ${nio.fileName ?: "?"} ($type, außerhalb des Projekts – Inhalt ausgeblendet)\n")
                continue
            }
            val rel = policy.relative(nio)
            // Prüft auch den realen Pfad (Symlinks/Junctions aus dem Projekt heraus). Bei verschobenen bzw. umbenannten
            // Dateien zählt zusätzlich der alte Pfad: Der Diff enthält auch dessen Inhalt.
            val allowed = policy.isReadAllowed(nio) && isBeforeAllowed(change, policy)
            if (!allowed) {
                stats.append("- $rel ($type, Inhalt ausgeblendet – gesperrte Datei)\n")
                continue
            }
            if (GENERATED.containsMatchIn(rel)) {
                stats.append("- $rel ($type, generiert – Inhalt ausgelassen)\n")
                continue
            }
            val before = content(change.beforeRevision)
            val after = content(change.afterRevision)
            if ((before != null && before.contains('\u0000')) || (after != null && after.contains('\u0000'))) {
                stats.append("- $rel ($type, binär)\n")
                continue
            }
            stats.append("- $rel ($type)\n")
            if (sb.length < MAX_TOTAL_CHARS) {
                sb.append(UnifiedDiff.create(rel, before, after, maxLines = maxLinesPerFile)).append('\n')
            }
        }
        val diff = if (sb.length > MAX_TOTAL_CHARS) sb.substring(0, MAX_TOTAL_CHARS) + "\n… (weitere Diffs gekürzt)\n" else sb.toString()
        "$stats\nDiff:\n$diff"
    }

    /** Darf der alte Stand gelesen werden? Ungültige Pfade und Pfade außerhalb des Projekts gelten als gesperrt. */
    private fun isBeforeAllowed(change: Change, policy: PathPolicy): Boolean {
        val before = change.beforeRevision?.file?.path ?: return true
        return toNioPath(before)?.let { policy.isReadAllowed(it) } ?: false
    }

    private fun pathOf(change: Change): String? =
        (change.afterRevision ?: change.beforeRevision)?.file?.path

    /** Pfad einer Änderung als NIO-Pfad; null bei fehlendem oder ungültigem Pfad. */
    fun nioPathOf(change: Change): Path? = pathOf(change)?.let { toNioPath(it) }

    fun toNioPath(path: String): Path? = try {
        Path.of(path)
    } catch (_: InvalidPathException) {
        null
    }

    private fun content(revision: ContentRevision?): String? = try {
        revision?.content
    } catch (_: Exception) {
        null
    }
}
