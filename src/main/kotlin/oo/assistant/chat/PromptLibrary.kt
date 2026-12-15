package oo.assistant.chat

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import oo.assistant.agent.Frontmatter
import oo.assistant.sandbox.ProjectSandbox
import java.nio.file.Files
import java.nio.file.Path

/** Slash-Befehl (`/name [Text]`): eingebaut, aus dem Projekt oder aus dem IDE-Konfigurationsordner des Nutzers. */
data class PromptCommand(
    val name: String,
    val description: String,
    /** Modus, in dem der Befehl läuft; `null` = aktueller Modus des Chats. */
    val mode: ChatMode?,
    val template: String,
    val source: Source,
    /** Datei des Prompts (Projekt: relativ, Nutzer: absolut); `null` bei eingebauten Befehlen. */
    val file: String? = null,
) {
    enum class Source(val label: String) { BUILTIN("eingebaut"), USER("eigener"), PROJECT("Projekt") }

    /** Text an das Modell: [ARGUMENTS]-Platzhalter ersetzen bzw. Zusatztext anhängen. */
    fun expand(arguments: String): String {
        val args = arguments.trim()
        if (template.contains(ARGUMENTS)) return template.replace(ARGUMENTS, args).trim()
        return if (args.isEmpty()) template.trim() else template.trim() + "\n\nZusätzliche Hinweise des Nutzers: " + args
    }

    companion object {
        const val ARGUMENTS = "\$ARGUMENTS"
    }
}

/**
 * Prompt-Bibliothek für Slash-Befehle und Editor-Aktionen.
 *
 * - Eingebaute Befehle (`/explain`, `/tests`, `/docs`, `/refactor`, `/review`, `/fix`, `/analyze`,
 *   `/review-changes`, `/explain-commit`, `/pr-description`, `/audit`)
 * - Nutzer-Prompts: `<IDE-Konfiguration>/oo-assistant/prompts/<name>.md`
 * - Projekt-Prompts: `.oo-assistant/prompts/<name>.md` (teilbar über das Repository, für den Agenten schreibgeschützt)
 *
 * Gleichnamige Prompts überschreiben in der Reihenfolge eingebaut < Nutzer < Projekt. Frontmatter (optional):
 * `description: …`, `mode: ask|plan|code|analyze`. Im Text steht `$ARGUMENTS` für den Text hinter dem Befehl;
 * fehlt der Platzhalter, wird der Text angehängt.
 */
object PromptLibrary {
    const val PROJECT_DIR = ".oo-assistant/prompts"
    private const val MAX_FILES = 100
    private const val MAX_FILE_BYTES = 64 * 1024
    private val LOG = logger<PromptLibrary>()
    private val NAME = Regex("[a-z0-9][a-z0-9_-]{0,39}")
    private val COMMAND = Regex("""^/([A-Za-z0-9][A-Za-z0-9_-]{0,39})(?:\s+([\s\S]*))?$""")

    /** Eigene Befehle, die nicht über die Bibliothek laufen (z. B. `/compact`). */
    val RESERVED = setOf("compact", "komprimieren")

    val EXPLAIN = PromptCommand(
        "explain", "Code erklären", ChatMode.ASK,
        """
        Erkläre den Code aus dem Kontext (angehängter Ausschnitt bzw. Markierung, sonst die aktive Datei an der Cursorposition):
        Zweck, Ablauf, wichtige Abhängigkeiten und Besonderheiten. Verweise auf relevante Stellen mit Datei:Zeile.
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val TESTS = PromptCommand(
        "tests", "Unit-Tests erzeugen", ChatMode.CODE,
        """
        Schreibe Unit-Tests für den Code aus dem Kontext (angehängter Ausschnitt bzw. Markierung, sonst das Symbol an der Cursorposition).
        Suche zuerst vorhandene Tests im Projekt und übernimm deren Framework, Ordnerstruktur, Namensschema und Hilfsklassen.
        Decke den Normalfall, Randfälle und Fehlerfälle ab. Ändere keinen Produktivcode; falls Code schwer testbar ist, sag es.
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val DOCS = PromptCommand(
        "docs", "Dokumentation erzeugen", ChatMode.CODE,
        """
        Ergänze bzw. aktualisiere die Dokumentationskommentare (z. B. PHPDoc, JSDoc, KDoc – passend zur Sprache) für den Code
        aus dem Kontext (angehängter Ausschnitt bzw. Markierung, sonst das Symbol an der Cursorposition). Beschreibe Zweck,
        Parameter, Rückgabewerte und Exceptions knapp und präzise; übernimm die Konventionen des Projekts. Ändere keine Logik.
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val REFACTOR = PromptCommand(
        "refactor", "Refactoring vorschlagen", ChatMode.ASK,
        """
        Schlage Refactorings für den Code aus dem Kontext vor (angehängter Ausschnitt bzw. Markierung, sonst das Symbol an der
        Cursorposition): Lesbarkeit, Struktur, Duplikate, Benennung, Typisierung, Testbarkeit. Begründe jeden Vorschlag kurz,
        ordne nach Nutzen und zeige den geänderten Code als Codeblock (mit Dateipfad davor). Ändere keine Dateien.
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val REVIEW = PromptCommand(
        "review", "Probleme finden", ChatMode.ASK,
        """
        Prüfe den Code aus dem Kontext (angehängter Ausschnitt bzw. Markierung, sonst das Symbol an der Cursorposition) auf
        Fehler und Risiken: Logikfehler, Randfälle, Null-/Typfehler, Fehlerbehandlung, Sicherheit (z. B. Injection, fehlende
        Validierung, Rechte), Performance. Nenne jeden Befund mit Datei:Zeile, Schweregrad und konkretem Vorschlag.
        Keine Stilfragen ohne Auswirkung. Ändere keine Dateien. Wenn nichts Relevantes auffällt, sag das.
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val FIX = PromptCommand(
        "fix", "Problem beheben", ChatMode.CODE,
        """
        Behebe das folgende Problem im Code aus dem Kontext. Finde zuerst die Ursache (nicht nur das Symptom), ändere so wenig
        wie nötig und prüfe danach mit get_problems.

        ${PromptCommand.ARGUMENTS}
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val ANALYZE = PromptCommand(
        "analyze", "Fehler/Stacktrace analysieren", ChatMode.ASK,
        """
        Analysiere den Fehler bzw. die Ausgabe (angehängte Konsolenausgabe, sonst Stacktrace aus der Nachricht):
        Was ist passiert, was ist die wahrscheinliche Ursache? Suche die betroffenen Stellen im Projekt mit den Tools und
        verweise mit Datei:Zeile darauf. Schlage eine konkrete Lösung vor (Code als Codeblock mit Dateipfad davor).
        Frameworks/Vendor-Code nur erwähnen, wenn die Ursache dort liegt.

        ${PromptCommand.ARGUMENTS}
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )

    val REVIEW_CHANGES = PromptCommand(
        "review-changes", "Änderungen vor dem Commit prüfen", ChatMode.ASK,
        """
        Prüfe die angehängten Änderungen (Diff; fehlt er, die lokalen Änderungen über vcs_status/vcs_diff) vor dem Commit auf
        Fehler und Risiken: Logikfehler, Randfälle, fehlende Fehlerbehandlung, Sicherheit (Injection, Validierung, Rechte,
        Geheimnisse im Code), vergessene Debug-Ausgaben, auskommentierten Code und TODOs, unvollständige Umbenennungen,
        Widersprüche zwischen den Dateien, fehlende Tests oder Doku bei geänderten Schnittstellen.
        Lies den umgebenden Code mit den Tools, wenn der Diff allein nicht reicht. Wirkt der Diff unplausibel (z. B. eine
        ganze Datei geändert bei kleiner Änderung), prüfe das selbst mit vcs_diff, statt dem Nutzer Prüfungen aufzutragen.

        Melde nur, was ein sorgfältiger Reviewer vor dem Commit tatsächlich ansprechen würde:
        - Keine hypothetischen Risiken („könnte lang werden“), keine reinen Stilfragen.
        - Jede Ursache nur einmal, auch wenn sie mehrere Stellen betrifft.
        - Fehlende Tests nur, wenn nicht-triviale Logik hinzukommt oder sich ändert.
        - Probleme, die schon vor der Änderung bestanden, höchstens als [vorbestehend] und nur, wenn sie relevant sind.

        Schweregrade:
        - hoch: Fehlverhalten im normalen Gebrauch, Sicherheitsproblem oder Datenverlust
        - mittel: echter Fehler in einem Randfall oder klarer Widerspruch zwischen den geänderten Dateien
        - niedrig: echter, aber unkritischer Mangel (z. B. vergessene Debug-Ausgabe, irreführender Name)

        Antworte nur mit einer Liste, sortiert nach Schweregrad, jeder Punkt genau in dieser Form:
        - [hoch|mittel|niedrig|vorbestehend] `pfad:zeile` – Problem. **Vorschlag:** konkrete Änderung
        (Zeile in der neuen Fassung.) Keine Überschriften, keine Einleitung, keine Liste geprüfter Punkte, kein Fazit.
        Fällt nichts Relevantes auf, sag das in einem Satz. Ändere keine Dateien.

        ${PromptCommand.ARGUMENTS}
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val EXPLAIN_COMMIT = PromptCommand(
        "explain-commit", "Commits erklären", ChatMode.ASK,
        """
        Erkläre die angehängten Commits (Commit-Messages und Diffs): Was wurde geändert und warum – leite die Absicht aus Code
        und Messages ab. Gliedere nach Themen statt nach Dateien, verweise auf wichtige Stellen mit `pfad:zeile` und weise auf
        Auffälligkeiten oder Risiken hin. Lies den umgebenden Code mit den Tools, wenn nötig. Ändere keine Dateien.

        ${PromptCommand.ARGUMENTS}
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )
    val PR_DESCRIPTION = PromptCommand(
        "pr-description", "Pull-Request-Beschreibung erzeugen", ChatMode.ASK,
        """
        Schreibe eine Pull-Request-Beschreibung für die angehängten Änderungen (Commits und Diff gegenüber dem Basis-Branch;
        fehlen sie, nutze die lokalen Änderungen über vcs_status/vcs_diff und sag dazu, dass „PR-Beschreibung erzeugen“ im
        Git-Menü den ganzen Branch einbezieht).
        Aufbau: erste Zeile der Titel, danach Markdown mit den Abschnitten „Zusammenfassung“, „Änderungen“ (nach Thema
        gruppiert), „Testen“ (konkrete Schritte) und – nur wenn zutreffend – „Hinweise für Reviewer“ (Risiken, Migrationen,
        Breaking Changes). Sprache wie die Commit-Messages, sonst Deutsch; Projektregeln zu PRs haben Vorrang.
        Gib Titel und Beschreibung zusammen in einem einzigen ```markdown-Codeblock aus, damit man sie kopieren kann.
        Ändere keine Dateien.

        ${PromptCommand.ARGUMENTS}
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )

    val AUDIT = PromptCommand(
        "audit", "Gründliche Analyse mit Sub-Agenten", ChatMode.ANALYZE,
        """
        Analysiere gründlich: ${PromptCommand.ARGUMENTS}
        (Fehlt das Ziel, frag mit ask_user nach dem Bereich, z. B. einem Ablauf, Feature oder Modul.)

        Erfasse Architektur und Ablauf und suche Schwachstellen und Lücken. Prüfe je nach Bereich insbesondere:
        - Sicherheit: Eingabevalidierung, Autorisierung (Zugriff auf fremde Objekte über IDs), CSRF, Injection, vom Client
          manipulierbare Werte, Umgang mit Geheimnissen und personenbezogenen Daten (auch in Logs und Mails)
        - Korrektheit: Geschäftsregeln, Berechnungen (Rundung, Währung, Steuern), Zustandsübergänge, Randfälle
        - Nebenläufigkeit und Robustheit: doppelte Requests, Race Conditions, Idempotenz, Transaktionen und Rollback,
          Fehlerbehandlung bei externen Diensten (Timeouts, Retries, unerwartete Antworten)
        - Architektur: Verantwortlichkeiten, Kopplung, Duplikate, Testbarkeit, fehlende Tests für kritische Pfade
        """.trimIndent(),
        PromptCommand.Source.BUILTIN,
    )

    val BUILTIN: List<PromptCommand> = listOf(EXPLAIN, TESTS, DOCS, REFACTOR, REVIEW, FIX, ANALYZE, REVIEW_CHANGES, EXPLAIN_COMMIT, PR_DESCRIPTION, AUDIT)

    /** `/name rest` → (name, rest); `null`, wenn kein Befehl. */
    fun parse(input: String): Pair<String, String>? {
        val match = COMMAND.matchEntire(input.trim()) ?: return null
        return match.groupValues[1].lowercase() to match.groupValues[2]
    }

    /** Alle Befehle (eingebaut, Nutzer, Projekt – später gewinnt), sortiert nach Name. */
    suspend fun load(project: Project): List<PromptCommand> {
        val byName = LinkedHashMap<String, PromptCommand>()
        BUILTIN.forEach { byName[it.name] = it }
        userPrompts().forEach { byName[it.name] = it }
        projectPrompts(project).forEach { byName[it.name] = it }
        return byName.values.sortedBy { it.name }
    }

    /** Ordner für eigene Prompts des Nutzers (nicht im Projekt, nicht roamend geteilt). */
    fun userDir(): Path = Path.of(PathManager.getConfigPath(), "oo-assistant", "prompts")

    private suspend fun userPrompts(): List<PromptCommand> = withContext(Dispatchers.IO) {
        val dir = userDir()
        markdownFiles(dir).mapNotNull { file ->
            try {
                if (Files.size(file) > MAX_FILE_BYTES) return@mapNotNull null
                parse(file.fileName.toString(), Files.readString(file), PromptCommand.Source.USER, file.toString())
            } catch (e: Exception) {
                LOG.info("Prompt ${file.fileName} nicht lesbar: ${e.message}")
                null
            }
        }
    }

    /** Projekt-Prompts laufen durch die Sandbox (Deny-List, Symlinks, nur innerhalb des Projekts). */
    private suspend fun projectPrompts(project: Project): List<PromptCommand> = withContext(Dispatchers.IO) {
        val policy = try {
            ProjectSandbox.get(project).policy()
        } catch (_: Exception) {
            return@withContext emptyList()
        }
        val dir = try {
            policy.resolveForRead(PROJECT_DIR)
        } catch (_: Exception) {
            return@withContext emptyList()
        }
        markdownFiles(dir).mapNotNull { file ->
            try {
                val rel = "$PROJECT_DIR/${file.fileName}"
                val path = policy.resolveForRead(rel)
                if (!Files.isRegularFile(path) || Files.size(path) > MAX_FILE_BYTES) return@mapNotNull null
                parse(file.fileName.toString(), Files.readString(path), PromptCommand.Source.PROJECT, rel)
            } catch (e: Exception) {
                LOG.info("Projekt-Prompt ${file.fileName} übersprungen: ${e.message}")
                null
            }
        }
    }

    private fun markdownFiles(dir: Path): List<Path> = try {
        if (!Files.isDirectory(dir)) emptyList()
        else Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".md", ignoreCase = true) }
                .sorted()
                .limit(MAX_FILES.toLong())
                .toList()
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** Prompt aus einer Datei; `null` bei ungültigem Namen oder leerem Inhalt. */
    internal fun parse(fileName: String, content: String, source: PromptCommand.Source, file: String? = null): PromptCommand? {
        val name = fileName.substringBeforeLast('.').lowercase()
        if (!NAME.matches(name) || name in RESERVED) return null
        val parsed = Frontmatter.parse(content)
        val body = parsed.body.trim()
        if (body.isEmpty() || body.contains('\u0000')) return null
        val mode = when (parsed.value("mode")?.lowercase()) {
            "ask" -> ChatMode.ASK
            "plan" -> ChatMode.PLAN
            "code" -> ChatMode.CODE
            "analyze", "analyse" -> ChatMode.ANALYZE
            "orchestrate", "orchestrator" -> ChatMode.ORCHESTRATE
            else -> null
        }
        val description = parsed.value("description") ?: body.lineSequence().first().take(80)
        return PromptCommand(name, description, mode, body, source, file)
    }

    /** Vorlage für einen neuen Prompt (Aktion „Neuer Projekt-Prompt“). */
    fun template(name: String): String = """
        ---
        description: Kurzbeschreibung für die Befehlsliste
        # mode: ask, plan, code, analyze (gründliche Analyse mit Sub-Agenten) oder orchestrate (Umsetzung mit Sub-Agenten)
        mode: ask
        ---
        Beschreibe hier die Aufgabe für den Assistenten. Aufruf im Chat mit /$name [Zusatztext].
        Der Zusatztext ersetzt ${PromptCommand.ARGUMENTS} – ohne Platzhalter wird er angehängt.

        ${PromptCommand.ARGUMENTS}
    """.trimIndent() + "\n"

    fun isValidName(name: String): Boolean = NAME.matches(name) && name !in RESERVED
}
