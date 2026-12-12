package oo.assistant

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import oo.assistant.changes.ChangeTracker
import oo.assistant.llm.ModelCatalog
import oo.assistant.mcp.McpManager
import oo.assistant.settings.CredentialsStore

/** Lädt Zugangsdaten und Modellliste vorab im Hintergrund, damit der erste Chat schnell startet. */
class StartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        withContext(Dispatchers.IO) {
            try {
                val connection = CredentialsStore.load()
                if (connection.isComplete) ModelCatalog.get().refresh()
            } catch (e: Exception) {
                logger<StartupActivity>().info("OO Assistant: Vorladen fehlgeschlagen: ${e.message}")
            }
        }
        ChangeTracker.get(project).refreshAsync()
        McpManager.get().ensureLoaded()
    }
}
