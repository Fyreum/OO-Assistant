package oo.assistant.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

class ProjectAssistantSettingsState : BaseState() {
    var rulesPath by string(".oo-assistant/rules.md")
    /** Standard aus: fremde Repositories sollen den Agenten nicht per AGENTS.md steuern können. */
    var readAgentsMd by property(false)
    var denyPatterns by string("")
    var writeDenyPatterns by string("")
}

/** Projektweite, teilbare Einstellungen (.idea/oo-assistant.xml). */
@Service(Service.Level.PROJECT)
@State(name = "OOAssistantProjectSettings", storages = [Storage("oo-assistant.xml")])
class ProjectAssistantSettings : SimplePersistentStateComponent<ProjectAssistantSettingsState>(ProjectAssistantSettingsState()) {
    companion object {
        fun get(project: Project): ProjectAssistantSettingsState = project.service<ProjectAssistantSettings>().state
    }
}
