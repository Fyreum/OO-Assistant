package oo.assistant.vcs

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.vcs.log.VcsFullCommitDetails
import com.intellij.vcs.log.VcsLogDataKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.ChatService
import oo.assistant.chat.ChatSnippet
import oo.assistant.chat.PromptCommand
import oo.assistant.chat.PromptLibrary
import oo.assistant.chat.SnippetOrigin
import oo.assistant.ui.AssistantIcons
import oo.assistant.ui.ChatToolWindowFactory
import oo.assistant.ui.CodeCommandAction
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Diff-Anhang für den Chat (Herkunft „Änderungen“). */
internal fun diffAttachment(title: String, text: String) =
    AttachmentRef("", chat = ChatSnippet(title, text, SnippetOrigin.DIFF))

/** Öffnet den Chat und startet [command] mit einem im Hintergrund ermittelten Diff. */
internal fun runVcsCommand(project: Project, command: PromptCommand, prepare: suspend () -> List<AttachmentRef>) {
    val service = ChatService.get(project)
    if (service.isRunning) {
        CodeCommandAction.notify(project, "OO Assistant arbeitet noch – bitte warten oder den laufenden Auftrag abbrechen.")
        return
    }
    ChatToolWindowFactory.showChat(project)
    service.runCommandAsync(command, "", prepare = prepare)
}

/**
 * Commit-Fenster (Toolbar der Commit-Message bzw. Kontextmenü der Änderungen): die zum Commit ausgewählten bzw.
 * markierten Änderungen im Ask-Modus prüfen lassen. Befunde erscheinen mit klickbaren `pfad:zeile`-Verweisen.
 */
class ReviewChangesAction : DumbAwareAction(
    "Änderungen prüfen (OO Assistant)",
    "Die ausgewählten Änderungen vor dem Commit auf Fehler und Risiken prüfen lassen",
    AssistantIcons.Assistant,
) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isVisible = e.project != null
        e.presentation.isEnabled = e.project != null && changes(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val changes = changes(e)
        if (changes.isEmpty()) return
        val title = if (changes.size == 1) "1 Datei" else "${changes.size} Dateien"
        runVcsCommand(project, PromptLibrary.REVIEW_CHANGES) {
            listOf(diffAttachment("Auswahl im Commit-Fenster, $title", DiffCollector.collect(project, changes)))
        }
    }

    /** Kontextmenü: markierte Änderungen; Toolbar der Commit-Message: die zum Commit angehakten. */
    private fun changes(e: AnActionEvent): List<Change> {
        val selected = e.getData(VcsDataKeys.CHANGES)?.toList().orEmpty()
        val included = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)?.getIncludedChanges().orEmpty()
        return if (e.isFromContextMenu) selected.ifEmpty { included } else included.ifEmpty { selected }
    }
}

/** VCS-Log: markierte Commits erklären lassen bzw. daraus eine PR-Beschreibung erzeugen. */
abstract class LogCommitsAction(private val command: () -> PromptCommand) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val count = e.getData(VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION)?.commits?.size ?: 0
        e.presentation.isVisible = e.project != null && count > 0
        e.presentation.isEnabled = count in 1..MAX_COMMITS
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selection = e.getData(VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION) ?: return
        if (selection.commits.size > MAX_COMMITS) return
        // Details (inkl. Änderungen) lädt das Log asynchron und ruft den Consumer im EDT auf
        selection.requestFullDetails { details ->
            if (details.isEmpty()) return@requestFullDetails
            runVcsCommand(project, command()) {
                listOf(diffAttachment(CommitRenderer.title(details), CommitRenderer.render(project, details)))
            }
        }
    }

    companion object {
        const val MAX_COMMITS = 30
    }
}

class ExplainCommitsAction : LogCommitsAction({ PromptLibrary.EXPLAIN_COMMIT })

class PrDescriptionFromCommitsAction : LogCommitsAction({ PromptLibrary.PR_DESCRIPTION })

/** Commits als Text für das Modell: Kopfzeilen und Messages aller Commits, danach die Diffs (gekürzt). */
object CommitRenderer {
    private const val MAX_DIFF_CHARS = 60_000
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

    fun title(commits: List<VcsFullCommitDetails>): String {
        val sorted = commits.sortedBy { it.commitTime }
        val first = sorted.first()
        return if (sorted.size == 1) {
            "Commit ${first.id.toShortString()}: ${first.subject.take(60)}"
        } else {
            "${sorted.size} Commits ${first.id.toShortString()}…${sorted.last().id.toShortString()}"
        }
    }

    suspend fun render(project: Project, commits: List<VcsFullCommitDetails>): String = withContext(Dispatchers.IO) {
        val sorted = commits.sortedBy { it.commitTime }
        val sb = StringBuilder()
        sb.append("Commits (oldest first):\n")
        for (commit in sorted) sb.append(header(commit))
        sb.append('\n')
        var budget = MAX_DIFF_CHARS
        for (commit in sorted) {
            if (budget <= 0) {
                sb.append("… (diffs of further commits omitted – inspect files with the tools if needed)\n")
                break
            }
            val diff = DiffCollector.collect(project, commit.changes.toList())
            val part = if (diff.length > budget) diff.take(budget) + "\n… (diff truncated)\n" else diff
            sb.append("=== Changes in ").append(commit.id.toShortString()).append(" ===\n").append(part).append('\n')
            budget -= part.length
        }
        sb.toString()
    }

    /** Kopf eines Commits: Hash, Autor, Datum, vollständige Message (eingerückt). */
    fun header(commit: com.intellij.vcs.log.VcsCommitMetadata): String = buildString {
        append("- ").append(commit.id.toShortString())
            .append(" | ").append(commit.author.name)
            .append(" | ").append(DATE.format(Instant.ofEpochMilli(commit.authorTime)))
            .append('\n')
        commit.fullMessage.trim().lines().forEach { append("    ").append(it).append('\n') }
    }
}
