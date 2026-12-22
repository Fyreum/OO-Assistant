package oo.assistant.vcs

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.ui.BooleanCommitOption
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.checkin.CommitCheck
import com.intellij.openapi.vcs.checkin.CommitInfo
import com.intellij.openapi.vcs.checkin.CommitProblem
import com.intellij.openapi.vcs.checkin.CommitProblemWithDetails
import com.intellij.openapi.vcs.ui.RefreshableOnComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import oo.assistant.agent.Prompts
import oo.assistant.agent.RulesLoader
import oo.assistant.chat.ChatService
import oo.assistant.chat.PromptLibrary
import oo.assistant.llm.LiteLlmClient
import oo.assistant.llm.LlmException
import oo.assistant.llm.UtilityRequest
import oo.assistant.settings.AssistantSettings
import oo.assistant.ui.ChatToolWindowFactory

/** Commit-Prüfung „Mit OO Assistant prüfen“ (Checkbox im Commit-Fenster, standardmäßig aus). */
class CommitReviewCheckFactory : CheckinHandlerFactory() {
    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler = CommitReviewCheck(panel.project)
}

/**
 * Prüft die Änderungen vor dem Commit mit dem Chat-Modell (eine Anfrage, ohne Tools). Findet das Modell etwas,
 * zeigt das Commit-Fenster einen Hinweis mit „Im Chat anzeigen“ und „Trotzdem committen“; Befunde blockieren also
 * nicht. Fehler (kein Modell, Netzwerk) melden sich als Benachrichtigung und lassen den Commit durch.
 */
class CommitReviewCheck(private val project: Project) : CheckinHandler(), CommitCheck {

    override fun getBeforeCheckinConfigurationPanel(): RefreshableOnComponent =
        BooleanCommitOption.create(project, this, false, "Mit OO Assistant prüfen", AssistantSettings.get()::reviewBeforeCommit)

    override fun getExecutionOrder(): CommitCheck.ExecutionOrder = CommitCheck.ExecutionOrder.LATE

    override fun isEnabled(): Boolean = AssistantSettings.get().reviewBeforeCommit

    override fun isDumbAware(): Boolean = true

    override suspend fun runCheck(commitInfo: CommitInfo): CommitProblem? {
        val changes = commitInfo.committedChanges
        if (changes.isEmpty()) return null
        val settings = AssistantSettings.get()
        val model = settings.chatModel?.takeIf { it.isNotBlank() } ?: settings.smallModel?.takeIf { it.isNotBlank() }
        if (model == null) {
            notify("Commit-Prüfung übersprungen: kein Modell konfiguriert.")
            return null
        }
        return try {
            val diff = DiffCollector.collect(project, changes)
            val rules = RulesLoader.load(project).text
            val body = UtilityRequest.body(
                model, Prompts.commitReview(rules),
                "Commit message:\n${commitInfo.commitMessage.trim().ifEmpty { "(empty)" }}\n\n$diff", MAX_TOKENS,
            )
            val client = withContext(Dispatchers.IO) { LiteLlmClient.fromSettings() }
            val result = client.streamChat(body)
            val findings = CommitReviewResult.evaluate(result.content, truncated = result.finishReason == "length") ?: return null
            ReviewProblem(findings, diffAttachment("Commit-Auswahl, ${changes.size} Datei(en)", diff), model)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.info("Commit-Prüfung fehlgeschlagen", e)
            notify("Commit-Prüfung übersprungen: ${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    private fun notify(text: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("OO Assistant")
            .createNotification(text, NotificationType.WARNING)
            .notify(project)
    }

    private class ReviewProblem(
        private val findings: String,
        private val diff: oo.assistant.chat.AttachmentRef,
        private val model: String,
    ) : CommitProblemWithDetails {
        private val count = CommitReviewResult.count(findings)

        override val text: String
            get() = if (count <= 1) "OO Assistant hat einen Hinweis zu den Änderungen" else "OO Assistant hat $count Hinweise zu den Änderungen"

        override val showDetailsAction: String get() = "Im Chat anzeigen"

        override fun showDetails(project: Project) {
            ChatToolWindowFactory.showChat(project)
            val opened = ChatService.get(project).openAnswered(
                title = "Commit-Prüfung",
                display = "/${PromptLibrary.REVIEW_CHANGES.name} (vor dem Commit)",
                prompt = PromptLibrary.REVIEW_CHANGES.expand(""),
                attachments = listOf(diff),
                answer = findings,
                model = model,
            )
            if (!opened) {
                NotificationGroupManager.getInstance().getNotificationGroup("OO Assistant")
                    .createNotification("Commit-Prüfung", findings, NotificationType.INFORMATION)
                    .notify(project)
            }
        }
    }

    private companion object {
        val LOG = logger<CommitReviewCheck>()
        /** Einschließlich Denk-Tokens. */
        const val MAX_TOKENS = 16_000
    }
}

/** Auswertung der Antwort: `OK` = keine Befunde, sonst `ISSUES` und eine Markdown-Liste. */
object CommitReviewResult {
    /**
     * Wie [findings], aber eine leere oder ohne Befund abgeschnittene Antwort ([truncated] = Ausgabelimit erreicht) gilt
     * nicht als „nichts gefunden“, sondern wirft eine [LlmException]: Geprüft wurde dann nichts.
     */
    fun evaluate(answer: String, truncated: Boolean): String? {
        val findings = findings(answer)
        if (truncated) {
            return findings?.plus("\n\n*Die Antwort wurde am Ausgabelimit abgeschnitten – die Liste ist möglicherweise unvollständig.*")
                ?: throw LlmException("Ausgabelimit erreicht, bevor ein Ergebnis vorlag.")
        }
        if (answer.isBlank()) throw LlmException("Das Modell hat eine leere Antwort geliefert.")
        return findings
    }

    /** Befunde als Markdown; `null`, wenn das Modell nichts Relevantes gefunden hat. */
    fun findings(answer: String): String? {
        val text = answer.trim().removePrefix("```").removeSuffix("```").trim()
        val first = text.lineSequence().firstOrNull()?.trim()?.trim('*', '`', '.', ' ')?.uppercase().orEmpty()
        // „OK“ (auch „OK – nichts gefunden“), solange keine Liste folgt
        if (Regex("^OK\\b").containsMatchIn(first) && text.lines().none { LIST_ITEM.containsMatchIn(it) }) return null
        val rest = if (first == "ISSUES" || first == "OK") text.lines().drop(1).joinToString("\n").trim() else text
        return rest.ifBlank { null }
    }

    /** Anzahl der Listenpunkte (mindestens 1). */
    fun count(findings: String): Int =
        findings.lines().count { LIST_ITEM.containsMatchIn(it) }.coerceAtLeast(1)

    private val LIST_ITEM = Regex("""^\s{0,3}([-*•]|\d+[.)])\s+""")
}
