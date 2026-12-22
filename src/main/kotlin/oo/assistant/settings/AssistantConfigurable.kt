package oo.assistant.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.runBlockingCancellable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.bindValue
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.builder.selected
import oo.assistant.llm.LiteLlmClient
import oo.assistant.mcp.McpServersPanel
import javax.swing.DefaultComboBoxModel
import javax.swing.JCheckBox

/** Einstellungen › Tools › OO Assistant */
class AssistantConfigurable : BoundConfigurable("OO Assistant") {
    private val s get() = AssistantSettings.get()
    private var url = ""
    private var key = ""
    private lateinit var urlField: JBTextField
    private lateinit var keyField: JBPasswordField
    private lateinit var testResult: javax.swing.JLabel
    private val smallModels = DefaultComboBoxModel<String>()
    /** Eigenes Modell-Objekt: ein geteiltes ComboBoxModel hätte eine gemeinsame Auswahl. */
    private val subagentModels = DefaultComboBoxModel<String>()
    private val implementModels = DefaultComboBoxModel<String>()

    override fun createPanel(): DialogPanel {
        val connection = CredentialsStore.loadFromEdt()
        url = connection.baseUrl
        key = connection.apiKey
        if (smallModels.size == 0) oo.assistant.llm.ModelCatalog.get().models.forEach { smallModels.addElement(it) }
        if (subagentModels.size == 0) oo.assistant.llm.ModelCatalog.get().models.forEach { subagentModels.addElement(it) }
        if (implementModels.size == 0) oo.assistant.llm.ModelCatalog.get().models.forEach { implementModels.addElement(it) }
        return panel {
            group("LiteLLM-Verbindung") {
                row("URL:") {
                    urlField = textField().bindText(::url).columns(COLUMNS_LARGE)
                        .comment("Basis-URL des internen LiteLLM-Proxys, z. B. https://litellm.intern.example").component
                }
                row("API-Key:") {
                    keyField = passwordField().bindText(::key).columns(COLUMNS_LARGE)
                        .comment("URL und Key werden im Passwortspeicher der IDE abgelegt, nicht in Konfigurationsdateien.").component
                }
                row {
                    button("Verbindung testen") { testConnection() }
                    testResult = label("").component
                }
                row { comment("Proxy und Zertifikate: Einstellungen › Appearance & Behavior › System Settings › HTTP Proxy bzw. Tools › Server Certificates.") }
            }
            group("Modelle") {
                row { comment("Das Chat-Modell wird direkt in der Eingabeleiste des Chats gewählt.") }
                row("Kleines Modell:") {
                    comboBox(smallModels).applyToComponent { isEditable = true }
                        .bindItem({ s.smallModel.orEmpty() }, { s.smallModel = it.orEmpty() }).columns(COLUMNS_LARGE)
                        .comment("Für Commit-Messages, Chat-Titel und Kontext-Komprimierung (z. B. ein Haiku-Modell). Leer = aktuelles Chat-Modell.")
                }
                row("Max. Ausgabe-Tokens:") {
                    intTextField(256..200_000).bindIntText(s::maxOutputTokens)
                        .comment("Wird automatisch auf das Maximum des Modells begrenzt. Enthält bei Reasoning auch die Denk-Tokens.")
                }
                row("Kontextgröße (Fallback):") {
                    intTextField(4_000..2_000_000).bindIntText(s::defaultContextTokens)
                        .comment("Wird genutzt, wenn LiteLLM keine Modellinfos liefert.")
                }
                row("Prompt-Caching:") {
                    comboBox(CacheMode.entries).bindItem({ s.cacheMode }, { s.cacheMode = it ?: CacheMode.AUTO })
                }
                row { checkBox("Anthropic: 1h-Cache für System-Prompt und Tools").bindSelected(s::anthropicLongCacheTtl) }
                row {
                    checkBox("Anthropic: Gedankengang (Thinking) anfordern").bindSelected(s::requestThinkingSummary)
                        .comment("Claude ab Opus 4.7 bzw. Generation 5 sendet den Gedankengang nur auf Anfrage " +
                            "(<code>thinking.display = summarized</code>); Opus 4.7/4.8 denken nur mit gewählter Reasoning-Stufe nach. Ausschalten, falls der Proxy den Parameter ablehnt.")
                }
            }
            group("Modellkosten") {
                row {
                    comment("Das Geld-Icon in der Modellauswahl zeigt die Preisklasse – gemessen am Preis pro 1 Mio. " +
                        "Ausgabe-Tokens laut LiteLLM (ohne Preisangabe nach Modellfamilie). Vorgabe: Haiku grün, Sonnet orange, Opus rot.")
                }
                lateinit var mediumSpinner: javax.swing.JSpinner
                lateinit var highSpinner: javax.swing.JSpinner
                row("Orange ab (USD / 1 Mio.):") {
                    mediumSpinner = spinner(0.0..10_000.0, 0.5)
                        .bindValue({ oo.assistant.llm.ModelCosts.threshold(s.costMediumFrom) }, { s.costMediumFrom = it.toFloat() }).component
                }
                row("Rot ab (USD / 1 Mio.):") {
                    highSpinner = spinner(0.0..10_000.0, 0.5)
                        .bindValue({ oo.assistant.llm.ModelCosts.threshold(s.costHighFrom) }, { s.costHighFrom = it.toFloat() })
                        .validationOnApply {
                            if ((it.value as Number).toDouble() < (mediumSpinner.value as Number).toDouble()) error("Muss mindestens so hoch sein wie die Schwelle für Orange.") else null
                        }.component
                }
                row {
                    button("Vorgaben wiederherstellen") {
                        mediumSpinner.value = oo.assistant.llm.ModelCosts.DEFAULT_MEDIUM_FROM
                        highSpinner.value = oo.assistant.llm.ModelCosts.DEFAULT_HIGH_FROM
                    }
                }
            }
            group("Darstellung") {
                row("Schriftgröße Chat:") { spinner(9..32).bindIntValue(s::chatFontSize) }
                row("Schriftgröße Code:") { spinner(9..32).bindIntValue(s::codeFontSize) }
            }
            group("Agent") {
                row("Max. Schritte pro Lauf:") { intTextField(1..500).bindIntText(s::maxIterations) }
                row("Timeout pro Anfrage (s):") { intTextField(10..3600).bindIntText(s::requestTimeoutSeconds) }
                lateinit var autoCompactBox: Cell<JCheckBox>
                row {
                    autoCompactBox = checkBox("Kontext automatisch komprimieren").bindSelected(s::autoCompact)
                        .comment("Ältere Nachrichten werden vom kleinen Modell zusammengefasst; manuell jederzeit per <code>/compact [Fokus]</code>.")
                }
                row("Komprimieren ab (% Kontext):") {
                    intTextField(30..95).bindIntText(s::compactionThresholdPercent)
                        .comment("Bezogen auf das Kontextfenster abzüglich Antwort-Reserve.")
                }.enabledIf(autoCompactBox.selected)
                row("Große Datei ab (Zeilen):") { intTextField(50..10_000).bindIntText(s::largeFileLineThreshold) }
                row("Lesefenster (Zeilen):") {
                    intTextField(20..2_000).bindIntText(s::readWindowLines)
                        .comment("Standardanzahl Zeilen pro Lesezugriff; wird auf „Max. Lesefenster“ begrenzt.")
                }
                row("Max. Lesefenster (Zeilen):") {
                    intTextField(100..2_000).bindIntText(s::maxReadWindowLines)
                        .comment("Obergrenze, auch wenn das Modell mehr Zeilen anfordert.")
                }
                row("Max. Zeichen pro Tool-Ergebnis:") { intTextField(2_000..200_000).bindIntText(s::maxToolResultChars) }
                row { checkBox("Löschen/Verschieben von Dateien bestätigen").bindSelected(s::confirmDestructiveTools) }
            }
            group("Sub-Agenten (Analyse- und Orchestrator-Modus)") {
                row("Modell für Untersuchung/Prüfung:") {
                    comboBox(subagentModels).applyToComponent { isEditable = true }
                        .bindItem({ s.subagentModel.orEmpty() }, { s.subagentModel = it.orEmpty() }).columns(COLUMNS_LARGE)
                        .comment("Leer = Modell des Chats. Der Agent kann Modell und Reasoning je Aufgabe überschreiben, " +
                            "z. B. wenn du im Prompt „Nutze Sonnet für die Umsetzung“ schreibst.")
                }
                row("Max. Schritte (Untersuchung/Prüfung):") {
                    intTextField(5..200).bindIntText(s::subagentMaxIterations)
                        .comment("Danach liefert der Sub-Agent ohne weitere Tools seinen Bericht.")
                }
                row("Modell für Umsetzung:") {
                    comboBox(implementModels).applyToComponent { isEditable = true }
                        .bindItem({ s.implementModel.orEmpty() }, { s.implementModel = it.orEmpty() }).columns(COLUMNS_LARGE)
                        .comment("Orchestrator-Modus. Leer = Modell des Chats.")
                }
                row("Max. Schritte (Umsetzung):") {
                    intTextField(5..200).bindIntText(s::implementMaxIterations)
                }
                row("Max. gleichzeitig:") {
                    intTextField(1..6).bindIntText(s::subagentParallelism)
                        .comment("Mehr Parallelität ist schneller, trifft aber eher Rate-Limits des LiteLLM-Proxys.")
                }
            }
            group("Zugriffsschutz (global)") {
                row {
                    label("Gesperrte Pfade (lesen + schreiben), gitignore-Syntax, ! hebt auf:")
                }
                row {
                    textArea().bindText({ s.denyPatterns.orEmpty() }, { s.denyPatterns = it }).rows(8).align(AlignX.FILL)
                }
                row { comment("Immer gesperrt (firmenweit): " + ManagedPolicy.DENY_PATTERNS.joinToString(", ")) }
                row { label("Schreibgeschützte Pfade:") }
                row {
                    textArea().bindText({ s.writeDenyPatterns.orEmpty() }, { s.writeDenyPatterns = it }).rows(4).align(AlignX.FILL)
                }
                row { comment("Immer schreibgeschützt (firmenweit): " + ManagedPolicy.WRITE_DENY_PATTERNS.joinToString(", ")) }
                row {
                    comment("! hebt nur Muster derselben Ebene auf: Firmenvorgaben, globale und Projekt-Muster werden getrennt " +
                        "ausgewertet – gesperrt ist, was eine der Ebenen sperrt.")
                }
            }
            group("Commit-Messages") {
                row("Sprache:") { textField().bindText({ s.commitLanguage.orEmpty() }, { s.commitLanguage = it }) }
                row { label("Konvention:") }
                row {
                    textArea().bindText({ s.commitConvention.orEmpty() }, { s.commitConvention = it })
                        .rows(9).align(AlignX.FILL)
                        .applyToComponent { lineWrap = true; wrapStyleWord = true }
                }
                row {
                    comment("Der aktuelle Branchname wird mitgeschickt, damit das Modell z. B. die Jira-Ticketnummer übernehmen kann.")
                }
            }
            group("MCP-Server (Streamable HTTP)") {
                val servers = McpServersPanel()
                row {
                    cell(servers.component).align(AlignX.FILL)
                        .onApply { servers.apply() }
                        .onReset { servers.reset() }
                        .onIsModified { servers.isModified() }
                }
                row {
                    comment("Tools interner MCP-Server (z. B. Jira, Confluence) stehen dem Agenten als <code>mcp__name__tool</code> zur " +
                        "Verfügung. Nur HTTP-Server – lokale stdio-Server (Prozesse) werden nicht unterstützt. Verbindung über Proxy " +
                        "und Zertifikatsspeicher der IDE; selbst signierte Zertifikate unter Tools › Server Certificates hinterlegen.")
                }
            }
            group("Verlauf") {
                row("Chats aufbewahren (Tage, 0 = unbegrenzt):") { intTextField(0..3650).bindIntText(s::historyRetentionDays) }
            }
        }
    }

    override fun apply() {
        super.apply()
        // Erst speichern: Listener (z. B. die Startansicht des Chats) lesen die Zugangsdaten aus dem Cache
        CredentialsStore.save(LiteLlmConnection(url.trim(), key.trim()))
        AssistantSettings.fireChanged()
    }

    private fun testConnection() {
        val connection = LiteLlmConnection(urlField.text.trim(), String(keyField.password).trim())
        if (!connection.isComplete) {
            testResult.text = "URL und API-Key eintragen."
            return
        }
        val result = ProgressManager.getInstance().runProcessWithProgressSynchronously<Result<List<String>>, RuntimeException>({
            runCatching { runBlockingCancellable { LiteLlmClient(connection).listModels() } }
        }, "Verbindung zu LiteLLM testen…", true, null)
        result.onSuccess { models ->
            testResult.text = "✓ Verbunden – ${models.size} Modelle verfügbar"
            val selected = smallModels.selectedItem
            smallModels.removeAllElements()
            models.forEach { smallModels.addElement(it) }
            smallModels.selectedItem = selected
            val subSelected = subagentModels.selectedItem
            subagentModels.removeAllElements()
            models.forEach { subagentModels.addElement(it) }
            subagentModels.selectedItem = subSelected
            val implementSelected = implementModels.selectedItem
            implementModels.removeAllElements()
            models.forEach { implementModels.addElement(it) }
            implementModels.selectedItem = implementSelected
        }.onFailure { e ->
            testResult.text = "✗ " + (e.message ?: e.javaClass.simpleName).take(200)
        }
    }
}

/** Einstellungen › Tools › OO Assistant › Projekt */
class ProjectAssistantConfigurable(private val project: Project) : BoundConfigurable("Projekt") {
    override fun createPanel(): DialogPanel {
        val s = ProjectAssistantSettings.get(project)
        return panel {
            group("Projektregeln") {
                row("Regeldatei:") {
                    textField().bindText({ s.rulesPath.orEmpty() }, { s.rulesPath = it }).columns(COLUMNS_LARGE)
                        .comment("Relativ zum Projekt-Root, muss im Projekt liegen und darf nicht gesperrt sein. " +
                            "Wird beim Start jedes Chats eingelesen. Der Agent kann die Regeldatei und .oo-assistant/ nicht beschreiben.")
                }
                row {
                    checkBox("Zusätzlich AGENTS.md einlesen (nur bei vertrauenswürdigen Repositories)").bindSelected(s::readAgentsMd)
                        .comment("AGENTS.md stammt aus dem Repository und wird als Anweisung an den Agenten übernommen. " +
                            "Nur für Repositories aktivieren, deren Inhalt Sie vertrauen.")
                }
            }
            group("Zugriffsschutz (Projekt, zusätzlich zu den globalen Regeln)") {
                row { label("Gesperrte Pfade:") }
                row { textArea().bindText({ s.denyPatterns.orEmpty() }, { s.denyPatterns = it }).rows(6).align(AlignX.FILL) }
                row { label("Schreibgeschützte Pfade:") }
                row { textArea().bindText({ s.writeDenyPatterns.orEmpty() }, { s.writeDenyPatterns = it }).rows(4).align(AlignX.FILL) }
                row {
                    comment("! hebt nur Muster derselben Ebene auf – Projekt-Muster können globale oder firmenweite Sperren nicht aufheben.")
                }
                row { comment("Diese Einstellungen liegen in .idea/oo-assistant.xml und können mit dem Team geteilt werden.") }
            }
        }
    }
}
