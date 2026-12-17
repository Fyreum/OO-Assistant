package oo.assistant.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import oo.assistant.mcp.McpServerStore

/** Wie Prompt-Caching-Hinweise an LiteLLM übergeben werden. */
enum class CacheMode(val label: String) {
    AUTO("Automatisch (nach Modellname)"),
    ANTHROPIC("Anthropic cache_control"),
    OPENAI("OpenAI prompt_cache_key"),
    NONE("Aus"),
}

class AssistantSettingsState : BaseState() {
    /** Zuletzt in der Chat-Leiste gewähltes Modell (Vorgabe für neue Chats). */
    var chatModel by string("")
    var smallModel by string("")
    var maxIterations by property(40)
    /** Untersuchende und prüfende Sub-Agenten: Modell (leer = Modell des Chats); der Agent kann es je Aufgabe überschreiben. */
    var subagentModel by string("")
    /** Untersuchende und prüfende Sub-Agenten: Schrittbudget (danach wird eine Abschlussantwort erzwungen). */
    var subagentMaxIterations by property(30)
    /** Umsetzende Sub-Agenten (Orchestrator-Modus): Modell (leer = Modell des Chats). */
    var implementModel by string("")
    /** Umsetzende Sub-Agenten: Schrittbudget. */
    var implementMaxIterations by property(60)
    /** Höchstens so viele Sub-Agenten gleichzeitig (Rate-Limits des Proxys). */
    var subagentParallelism by property(3)
    var requestTimeoutSeconds by property(300)
    /** Wird pro Anfrage auf das Maximum des Modells begrenzt; kostet nur, was tatsächlich erzeugt wird. */
    var maxOutputTokens by property(32_000)
    var defaultContextTokens by property(128_000)
    var maxToolResultChars by property(24_000)
    var largeFileLineThreshold by property(300)
    var readWindowLines by property(300)
    var maxReadWindowLines by property(500)
    var autoCompact by property(true)
    var compactionThresholdPercent by property(80)
    var cacheMode by enum(CacheMode.AUTO)
    var anthropicLongCacheTtl by property(true)
    var denyPatterns by string(DEFAULT_DENY_PATTERNS.joinToString("\n"))
    var writeDenyPatterns by string(DEFAULT_WRITE_DENY_PATTERNS.joinToString("\n"))
    var confirmDestructiveTools by property(true)
    var commitLanguage by string("Deutsch")
    var commitConvention by string(DEFAULT_COMMIT_CONVENTION)
    /** Commit-Prüfung (Checkbox „Mit OO Assistant prüfen“ im Commit-Fenster) – kostet eine Anfrage pro Commit. */
    var reviewBeforeCommit by property(false)
    var historyRetentionDays by property(90)
    /**
     * Veraltet: MCP-Server liegen jetzt rechnerlokal in [oo.assistant.mcp.McpServerStore]. Bleibt nur, damit ein
     * alter Wert beim Laden dorthin übernommen und danach aus dieser (synchronisierten) Datei entfernt wird.
     */
    var mcpServersJson by string("")
    /** Preisklassen der Modellauswahl (USD pro 1 Mio. Ausgabe-Tokens): orange ab … , rot ab … */
    var costMediumFrom by property(oo.assistant.llm.ModelCosts.DEFAULT_MEDIUM_FROM.toFloat())
    var costHighFrom by property(oo.assistant.llm.ModelCosts.DEFAULT_HIGH_FROM.toFloat())
    /**
     * Anthropic (ab Opus 4.7 / Generation 5): Zusammenfassung des Gedankengangs anfordern
     * (`thinking.display = "summarized"`), sonst liefern diese Modelle leere Thinking-Blöcke.
     */
    var requestThinkingSummary by property(true)
    var chatFontSize by property(14)
    var codeFontSize by property(13)

    companion object {
        val DEFAULT_DENY_PATTERNS = listOf(
            ".env", ".env.*", "!.env.example", "!.env.dist",
            "*.pem", "*.key", "*.p12", "*.pfx", "*.kdbx",
            "id_rsa*", "id_ed25519*", ".git-credentials", ".npmrc",
            "auth.json", "secrets/", ".idea/workspace.xml",
        )
        val DEFAULT_WRITE_DENY_PATTERNS = listOf(
            ".git/", ".idea/", "vendor/", "node_modules/",
        )
        val DEFAULT_COMMIT_CONVENTION = """
            Genau eine Zeile im Format: [<Kategorie/Controller/Thema>] <Beschreibung> (<Jira-Ticket>)
            - Kategorie: betroffener Controller, Bereich oder Thema, z. B. AssortmentController, PermaWK, ADS
            - Beschreibung im Imperativ („Zeige …“, „Blende … aus“, „Aktiviere …“), kein Punkt am Ende
            - Jira-Ticket optional: nur angeben, wenn es aus dem Branchnamen hervorgeht (z. B. OOEC-123456), nie erfinden; sonst die Klammer weglassen
            Beispiele:
            [AssortmentController] Zeige Sortimentsfilter auch im mobilen an (OOEC-123456)
            [PermaWK] Blende Seitenleiste im mobilen aus (OOEC-123456)
            [ADS] Aktiviere Google Analytics Tracking
        """.trimIndent()
    }
}

/**
 * App-weite Einstellungen; werden über „Backup and Sync“ der IDE übertragen (Kategorie „Plugins“).
 * Nicht synchronisiert: Zugangsdaten (Passwortspeicher) und MCP-Server ([oo.assistant.mcp.McpServerStore]).
 */
@Service(Service.Level.APP)
@State(name = "OOAssistantSettings", storages = [Storage("oo-assistant.xml")], category = SettingsCategory.PLUGINS)
class AssistantSettings : SimplePersistentStateComponent<AssistantSettingsState>(AssistantSettingsState()) {
    override fun loadState(state: AssistantSettingsState) {
        super.loadState(state)
        // Alte MCP-Liste aus der synchronisierten Datei in den rechnerlokalen Speicher verschieben
        val legacy = state.mcpServersJson
        if (!legacy.isNullOrBlank()) {
            McpServerStore.adoptLegacy(legacy)
            state.mcpServersJson = ""
        }
    }

    companion object {
        fun get(): AssistantSettingsState = service<AssistantSettings>().state

        /** Benachrichtigt offene Chat-Fenster, z. B. nach Änderung der Schriftgröße. */
        fun fireChanged() {
            ApplicationManager.getApplication().messageBus.syncPublisher(AssistantSettingsListener.TOPIC).settingsChanged()
        }
    }
}

fun interface AssistantSettingsListener {
    fun settingsChanged()

    companion object {
        @JvmField
        val TOPIC = Topic.create("OO Assistant settings", AssistantSettingsListener::class.java)
    }
}

/**
 * Firmenweit vorgegebene Regeln, die Nutzer nicht entfernen können.
 * Vor einem Release zentral pflegen.
 */
object ManagedPolicy {
    val DENY_PATTERNS: List<String> = listOf(
        ".env", "*.pem", "*.key", "*.kdbx", ".git-credentials",
    )
    /**
     * Schreibschutz, der auch nicht über die Nutzer-/Projekt-Muster aufgehoben werden kann:
     * - `.git/`: Hooks und Konfiguration würden von Git ausgeführt bzw. ausgewertet.
     * - `.idea/`, `.run/`, `*.run.xml`: File Watcher (watcherTasks.xml), Startup-Tasks und
     *   Run-Konfigurationen – darüber könnte der Agent die IDE indirekt Prozesse starten lassen.
     * - `.oo-assistant/`: Regeln und Prompts; Schreibzugriff wäre eine dauerhafte Prompt-Injection für
     *   alle künftigen Chats.
     * - `/.aiignore`: Ausschlussliste des Projekts – der Agent darf sich keine Sperren selbst aufheben.
     */
    val RULES_WRITE_DENY_PATTERNS: List<String> = listOf(".oo-assistant/")
    val WRITE_DENY_PATTERNS: List<String> = listOf(".git/", ".idea/", ".run/", "*.run.xml", "/.aiignore") + RULES_WRITE_DENY_PATTERNS
}

fun String.toPatternList(): List<String> =
    lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
