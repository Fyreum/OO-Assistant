package oo.assistant.git

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withBackgroundProgress
import git4idea.changes.GitChangeUtils
import git4idea.history.GitHistoryUtils
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import oo.assistant.chat.PromptLibrary
import oo.assistant.ui.AssistantIcons
import oo.assistant.ui.CodeCommandAction
import oo.assistant.vcs.CommitRenderer
import oo.assistant.vcs.DiffCollector
import oo.assistant.vcs.diffAttachment
import oo.assistant.vcs.runVcsCommand
import java.nio.file.Path

/**
 * Git-Menü: Pull-Request-Beschreibung für den aktuellen Branch erzeugen – Commits und Diff gegenüber dem gewählten
 * Basis-Branch (ab dem Merge-Base, wie im Pull Request). Git läuft über das Git-Plugin der IDE.
 */
class PrDescriptionAction : DumbAwareAction(
    "PR-Beschreibung erzeugen (OO Assistant)",
    "Pull-Request-Beschreibung aus den Commits und dem Diff des aktuellen Branches gegenüber einem Basis-Branch erzeugen",
    AssistantIcons.Assistant,
) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && GitRepositoryManager.getInstance(project).repositories.isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val repository = repository(project) ?: return
        val current = repository.currentBranchName
        if (current == null) {
            CodeCommandAction.notify(project, "Kein Branch ausgecheckt (detached HEAD) – bitte zuerst einen Branch auschecken.")
            return
        }
        val candidates = BaseBranches.candidates(
            current,
            repository.branches.localBranches.map { it.name },
            repository.branches.remoteBranches.map { it.name },
        )
        if (candidates.isEmpty()) {
            CodeCommandAction.notify(project, "Kein anderer Branch als Basis gefunden.")
            return
        }
        val base = Messages.showEditableChooseDialog(
            "Basis-Branch, gegen den der Pull Request von „$current“ geht:",
            "PR-Beschreibung erzeugen",
            null,
            candidates.toTypedArray(),
            candidates.first(),
            null,
        )?.trim()?.takeIf { it.isNotEmpty() } ?: return
        runVcsCommand(project, PromptLibrary.PR_DESCRIPTION) {
            withBackgroundProgress(project, "Branch-Diff gegen $base wird ermittelt…") {
                listOf(diffAttachment("Branch $current gegen $base", render(project, repository, current, base)))
            }
        }
    }

    private suspend fun render(project: Project, repository: GitRepository, current: String, base: String): String = withContext(Dispatchers.IO) {
        // Drei-Punkte-Diff = Änderungen seit dem Merge-Base, genau das, was der Pull Request zeigt
        val changes = GitChangeUtils.getThreeDotDiffOrThrow(repository, base, "HEAD").toList()
        val commits = GitHistoryUtils.history(project, repository.root, "$base..HEAD", "--max-count=$MAX_COMMITS")
        if (changes.isEmpty() && commits.isEmpty()) throw IllegalStateException("Keine Änderungen zwischen $base und $current.")
        buildString {
            append("Branch: ").append(current).append(" → base: ").append(base).append('\n')
            append("Commits (").append(commits.size).append(if (commits.size >= MAX_COMMITS) "+, newest $MAX_COMMITS shown" else "")
                .append(", oldest first):\n")
            commits.sortedBy { it.commitTime }.forEach { append(CommitRenderer.header(it)) }
            append('\n').append(DiffCollector.collect(project, changes, maxLinesPerFile = DiffCollector.SUMMARY_LINES))
        }
    }

    /** Repository des Projekt-Roots, sonst das erste. */
    private fun repository(project: Project): GitRepository? {
        val repositories = GitRepositoryManager.getInstance(project).repositories
        val base = project.basePath?.let { runCatching { Path.of(it).normalize() }.getOrNull() }
        return repositories.firstOrNull { repo -> base != null && runCatching { Path.of(repo.root.path).normalize() == base }.getOrDefault(false) }
            ?: repositories.firstOrNull()
    }

    private companion object {
        const val MAX_COMMITS = 100
    }
}

/** Vorschläge für den Basis-Branch: übliche Hauptzweige zuerst, der aktuelle Branch nie. */
object BaseBranches {
    private val PREFERRED = listOf("origin/main", "origin/master", "origin/develop", "main", "master", "develop")

    fun candidates(current: String, local: Collection<String>, remote: Collection<String>): List<String> {
        val all = (remote + local).filter { it != current && !it.endsWith("/HEAD") }.toSet()
        return (PREFERRED.filter { it in all } + all.sorted()).distinct()
    }
}
