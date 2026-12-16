# OO Assistant – Umsetzungsplan

JetBrains-Plugin (primär PhpStorm ≥ 2026.3) als firmeninterner Ersatz für den JetBrains AI Assistant.
LLM-Zugriff ausschließlich über den internen LiteLLM-Proxy, Agent-Funktionen ausschließlich über IDE-APIs (kein Terminal, keine Shell).

---

## 1. Rahmenbedingungen → Architekturentscheidungen

| Einschränkung | Konsequenz für das Design |
|---|---|
| Nur intern, kein Marketplace | Verteilung über **Custom Plugin Repository** (`updatePlugins.xml` auf internem Webserver) oder ZIP-Installation. Keine Marketplace-Signatur-/Review-Pflichten, trotzdem Plugin Verifier in der CI. |
| Kein Terminal/PowerShell auf Ziel-PCs | **Kein Shell-Tool, kein `ProcessBuilder`** im Agenten. Alle Fähigkeiten laufen in-process über IntelliJ-APIs (PSI, VFS, Indizes, Refactorings, VCS-API). Keine stdio-MCP-Server (würden Prozesse starten). |
| Externe Anfragen über Firmen-Proxy | HTTP-Client nutzt **die Proxy- und Zertifikats-Einstellungen der IDE** (`JdkProxyProvider`, `CertificateManager`) statt eigener Konfiguration → TLS-Interception mit Firmen-CA funktioniert automatisch. |
| Strikte Gruppenrichtlinien | Keine Kindprozesse (auch kein JCEF-Helper, siehe UI-Entscheidung), keine Registry-Zugriffe, keine Schreibzugriffe außerhalb von IDE-Config/-System-Verzeichnis und Projekt. Keine nativen Libraries. |
| Agent nur im Projektordner | Zentraler **`PathGuard`**, durch den jeder Dateizugriff jedes Tools muss (kanonisieren, Symlinks/Junctions auflösen, Projekt-Root prüfen, Deny-List anwenden). |
| PhpStorm 2026.3+ | `sinceBuild = 263`, **kein `untilBuild`**, nur öffentliche/stabile API, Plugin Verifier gegen 263 + aktuelle EAP. PHP-spezifisches als optionale Abhängigkeit (`com.jetbrains.php`), damit das Plugin auch in IntelliJ IDEA/WebStorm läuft. |

---

## 2. Tech-Stack

- **Sprache:** Kotlin, Coroutines (Plattform-Dispatcher, `readAction`/`smartReadAction`/`writeCommandAction` aus `com.intellij.openapi.application`)
- **Build:** Gradle + IntelliJ Platform Gradle Plugin 2.x, Ziel `phpstorm("2026.3")`; Java-Toolchain gemäß Plattformvorgabe für 263 (in Phase 0 verifizieren).
  Build-Dependencies über internen Nexus/Artifactory-Mirror (JetBrains-Repos + Maven Central), da Build-Rechner ebenfalls hinter dem Proxy stehen.
- **UI:** Tool Window mit **Compose/Jewel** (in der Plattform gebündelt, inkl. Markdown-Renderer `jewel-markdown`). Grund: läuft in-process, kein Chromium-Helper-Prozess (`jcef_helper.exe` kann durch AppLocker/WDAC blockiert sein).
  *Fallback:* JCEF + gebündeltes markdown-it/highlight.js, falls Jewel-Markdown in 263 nicht ausreicht → Entscheidung im Spike (Phase 0).
  Einstellungen mit Kotlin UI DSL (`BoundConfigurable`).
  **Entscheidung bei der Umsetzung:** Swing statt Compose/Jewel. Markdown wird mit der gebündelten `org.jetbrains:markdown`-Bibliothek nach HTML gerendert (`JEditorPane` mit IDE-Stylesheet), Codeblöcke sind schreibgeschützte `EditorTextField`s mit IDE-Syntaxhervorhebung. Gründe: ebenfalls in-process (kein JCEF), stabile öffentliche APIs (Verifier ohne Experimental-/Deprecated-Meldungen), kein Compose-Compiler im Build.
- **Serialisierung:** kotlinx.serialization (JSON für API, Chat-Historie, Tool-Schemas)
- **HTTP:** `java.net.http.HttpClient` (SSE-Streaming über `BodyHandlers.ofLines()`), konfiguriert mit IDE-Proxy, IDE-SSLContext und Proxy-Authenticator.
- **Optional:** offizielles Kotlin MCP SDK für einen MCP-Client (nur Streamable-HTTP-Transport).

---

## 3. Gesamtarchitektur

```
┌──────────────────────────── Tool Window "OO Assistant" ────────────────────────────┐
│ Chat-Liste │ Chat-Verlauf (Markdown, Code-Blöcke, Tool-Call-Karten) │ Review-Panel  │
│            │ Composer: Modus [Ask|Plan|Code] · Modell · Anhänge(@)  │ (Diff)        │
└──────┬─────────────────────────────┬────────────────────────────────────┬──────────┘
       │                             │                                    │
  ChatService (project)        AgentRunner (project)                ChangeTracker (project)
  - Conversations              - Loop: LLM ↔ Tools                  - Snapshots vor 1. Write
  - HistoryStore               - ModePolicy (Toolset je Modus)      - LocalHistory-Label
                               - PromptBuilder (System, Regeln,     - Diff/Accept/Reject
                                 Anhänge, Projektinfos)
                               - ContextManager (Token-Budget,
                                 Kompaktierung)
                                     │
               ┌─────────────────────┼──────────────────────┐
         LiteLlmClient          ToolRegistry              RulesLoader
         (SSE, Tool Calls,      ├─ Read-Tools (PSI/Index)  (.oo-assistant/rules.md,
          /models, Usage)       ├─ Write-Tools (Document)   AGENTS.md optional)
               │                ├─ MCP-Client-Tools (opt.)
         IDE Proxy + Certs      └─ PathGuard + DenyList  ← jeder Zugriff
```

### Paketstruktur (Vorschlag)

```
src/main/kotlin/<firma>/ooassistant/
  settings/   AppSettings, ProjectSettings, Credentials (PasswordSafe), *Configurable
  llm/        LiteLlmClient, SseParser, dto/, ModelCatalog
  agent/      AgentRunner, ChatMode, ModePolicy, PromptBuilder, ContextManager, prompts/*.md
  tools/      AgentTool, ToolRegistry, ToolContext, PathGuard, DenyList
  tools/read/ ReadFile, ListDir, FindFiles, SearchText, SearchSymbol, FileStructure,
              FindUsages, GoToDefinition, TypeHierarchy, GetProblems, VcsStatus, OpenEditors
  tools/write/EditFile, WriteFile, CreateFile, DeleteFile, MoveFile, RenameSymbol, Reformat
  tools/php/  (optional, nur mit com.jetbrains.php) PhpClassInfo, PhpHierarchy …
  changes/    ChangeTracker, RunCheckpoint, ReviewPanel, HunkActions
  chat/       ChatService, Conversation, Message, HistoryStore, Attachments
  rules/      RulesLoader
  vcs/        GenerateCommitMessageAction, DiffCollector, ReviewChangesAction, CommitReviewCheck, Log-Aktionen
  git/        (optional, nur mit Git4Idea) PrDescriptionAction
  ui/         ChatToolWindowFactory, compose/…, actions/ (Add to Chat, Explain Selection …)
  mcp/        McpClient (Streamable HTTP), McpManager, McpToolsProvider, Einstellungen
src/main/resources/META-INF/plugin.xml, php-features.xml
```

---

## 4. Komponenten im Detail

### 4.1 Einstellungen & Credentials

- **PasswordSafe** (`com.intellij.credentialStore`):
  - `CredentialAttributes(generateServiceName("OO Assistant", "litellm"))` → `Credentials(user = <URL>, password = <API-Key>)`.
    URL und Key liegen damit gemeinsam im IDE-Passwortspeicher (wie gefordert).
  - Zugriff nie auf dem EDT (PasswordSafe kann blockieren) → im Hintergrund laden und cachen.
  - Funktioniert mit jedem konfigurierten Provider (KeePass/Windows-Credential-Manager). In Phase 0 auf einem GPO-Rechner prüfen.
- **App-Settings** (`PersistentStateComponent`, `SettingsCategory.PLUGINS` → über „Backup and Sync“ der IDE synchronisiert):
  Standardmodell Chat, kleines Modell (Commit/Kompaktierung/Titel), Max-Iterationen, Timeouts, globale Deny-List, Sprache der Commit-Messages, Debug-Logging.
  Nicht synchronisiert: Zugangsdaten (PasswordSafe) und die MCP-Server-Liste (`oo-assistant-mcp.xml`, `RoamingType.DISABLED`, rechnerlokal).
- **Projekt-Settings** (`.idea/oo-assistant.xml`, teilbar): Pfad zur Regeldatei, projektspezifische Deny-Patterns, Write-Deny-Patterns (z. B. `vendor/**`).
- **Optional „Managed Defaults“:** Firmenweite, nicht entfernbare Deny-Patterns/Modelle aus einer im Plugin gebündelten Datei → kann pro Release zentral gepflegt werden.
- Button **„Verbindung testen“** → `GET /v1/models`, zeigt Modelle/Fehler (Proxy, Zertifikat, 401) verständlich an.

### 4.2 LiteLLM-Client

- OpenAI-kompatible API von LiteLLM: `POST /v1/chat/completions` mit `stream: true`, `stream_options.include_usage`, `tools`, `tool_choice: auto`, `parallel_tool_calls`.
- **SSE-Parser** akkumuliert `delta.content` und `delta.tool_calls[i].function.arguments` (fragmentiertes JSON) bis `finish_reason`.
- **Modellkatalog:** `GET /v1/models` + `GET /model/info` (Kontextgröße `max_input_tokens`, Tool-Support) → Dropdown, Token-Budget.
- **Prompt-Caching:** zentrales Designziel, siehe eigener Abschnitt **4.12**.
- Robustheit: Retry mit Backoff bei 429/5xx, saubere Abbruchbehandlung (Coroutine-Cancel schließt Stream), Fehlermeldungen im Chat statt Exceptions.
- **Netz:** `HttpClient.newBuilder().proxy(JdkProxyProvider.getInstance().proxySelector).sslContext(CertificateManager.getInstance().sslContext).authenticator(JdkProxyProvider.getInstance().authenticator)` – respektiert IDE-Proxy inkl. „No proxy for“-Liste und Firmen-CA.

### 4.3 Tool-Schicht („MCP-artig“, in-process)

Einheitliches Interface mit MCP-kompatiblem Schema, damit interne Tools, optionale externe MCP-Tools und ggf. spätere Exposition über den IDE-eigenen MCP-Server identisch behandelt werden:

```kotlin
interface AgentTool {
    val name: String
    val description: String
    val inputSchema: JsonObject          // JSON Schema
    val access: ToolAccess               // READ | WRITE | EXECUTE
    suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult
}
```

- `ToolContext` enthält Projekt, `PathGuard`, `ChangeTracker`, Run-ID, Cancel-Token, Limits.
- Ergebnisse werden **größenbegrenzt** (z. B. 20–30 k Zeichen) und mit Hinweis „gekürzt, nutze offset/limit“ zurückgegeben.
- Fehler gehen als Tool-Result an das Modell (nicht als Exception), damit es sich korrigieren kann.
- Read-Tools laufen in `smartReadAction` (warten auf Indexierung statt `IndexNotReadyException`), parallele Read-Calls erlaubt; Write-Tools strikt sequenziell.

#### Lesende Tools (Ask, Plan, Code)

| Tool | IDE-API | Nutzen |
|---|---|---|
| `read_file(path, offset?, limit?)` | `FileDocumentManager` (liest **ungespeicherte** Editor-Inhalte), sonst VFS | Zeilennummeriert, fensterweise (Default ~300 Zeilen); große Dateien → Outline statt Inhalt (s. 4.11) |
| `read_symbol(path, symbol)` | PSI-TextRange des Elements | liest genau eine Methode/Klasse/Funktion (`Invoice::approve`) statt der ganzen Datei |
| `search_in_file(path, pattern, context?)` | Document + Regex | Treffer mit ±N Kontextzeilen innerhalb einer großen Datei |
| `list_directory(path, depth?)` | VFS + `ProjectFileIndex` (Excludes respektieren) | Orientierung |
| `find_files(pattern)` | `FilenameIndex` / Glob über `ProjectFileIndex` | schneller Dateifund ohne Scan |
| `search_text(query, regex?, glob?, case?)` | `FindInProjectUtil`/`FindModel` (Trigram-Index) | „grep“ über Index |
| `search_symbol(name, kind?)` | `ChooseByName`-Contributors (Klassen/Symbole), `PhpIndex` | semantische Suche |
| `get_file_structure(path)` | Structure View / PSI | Outline statt ganzer Datei → spart Tokens |
| `go_to_definition(path, line, symbol)` | PSI-Referenzauflösung | Navigation |
| `find_usages(symbol/position)` | `ReferencesSearch` | Impact-Analyse |
| `get_type_hierarchy(class)` | `DefinitionsScopedSearch` / `PhpIndex` | Vererbung, Interfaces |
| `get_problems(path)` | Daemon-Highlighting/Inspections für Datei | Feedback-Schleife nach Edits |
| `get_vcs_status()` / `get_diff(path?)` | `ChangeListManager` | geänderte Dateien |
| `get_open_editors()` / `get_selection()` | `FileEditorManager` | „was sieht der User gerade“ |

#### Schreibende Tools (nur Code-Modus)

| Tool | IDE-API | Anmerkung |
|---|---|---|
| `edit_file(path, edits[{old, new}])` | `Document` in `WriteCommandAction` | Exaktes Search/Replace (eindeutiger Treffer erforderlich) – robusteste Edit-Form für LLMs; Antwort nur Ausschnitt ±5 Zeilen um die Änderung |
| `replace_symbol(path, symbol, code)` | PSI-TextRange + Document | ersetzt eine komplette Methode/Funktion, ohne dass das Modell die Datei kennen muss |
| `insert_code(path, anchor, code)` | PSI (nach Symbol / am Klassenende) | neue Methoden/Imports einfügen |
| `write_file(path, content)` / `create_file` | VFS/Document | neue oder kleine Dateien; **bei bestehenden Dateien > ~300 Zeilen abgelehnt** → Modell muss gezielt editieren |
| `delete_file`, `move_file` | VFS (`SafeDelete` optional) | Bestätigung konfigurierbar |
| `rename_symbol(position, newName)` | `RenameProcessor` | echtes Refactoring inkl. aller Referenzen |
| `reformat(path)` / `optimize_imports(path)` | `ReformatCodeProcessor` | Code-Style des Projekts |

Alle Writes: gleiche Undo-Gruppe pro Run (`Ctrl+Z` funktioniert), vorher Snapshot über `ChangeTracker`.

#### Optional / später (EXECUTE, eigenes Opt-in)

- `run_tests(configName | file)` über **IDE-Run-Configurations** (PHPUnit), Ergebnis über SM-Test-Runner-Events. Startet zwar `php.exe` – aber genauso wie die IDE es ohnehin tut. Standardmäßig aus, mit Rückfrage pro Ausführung. Vorher mit IT/GPO klären.
- **MCP-Client** für interne MCP-Server (nur Streamable HTTP über Proxy, z. B. Wiki/Jira-Suche). stdio-Transport deaktiviert.

### 4.4 Sandbox: `PathGuard` & Deny-List

Jeder Pfad (Tool-Argument **und** jede Tool-Ausgabe, die Pfade/Inhalte enthält) läuft durch den Guard:

1. Relativ zum Projekt-Root auflösen, `normalize()`, dann `toRealPath()` → Symlinks/Junctions werden aufgelöst.
2. Muss unterhalb von `project.basePath` (kanonisch) liegen, Vergleich **case-insensitive** (Windows).
3. Windows-Sonderfälle ablehnen: UNC-Pfade, Laufwerkswechsel, Alternate Data Streams (`datei.txt:stream`), Gerätenamen (`CON`, `NUL`, …), 8.3-Kurznamen werden durch `toRealPath` normalisiert.
4. **Deny-List** (Glob, gitignore-ähnlich), Standard:
   `.env`, `.env.*`, `**/*.pem`, `**/*.key`, `**/*.p12`, `**/id_rsa*`, `auth.json`, `**/secrets/**`, `.idea/workspace.xml`, `**/*.kdbx`
   - gilt für Lesen, Schreiben, Suchen, Verzeichnislisten, Anhänge, Diffs (Commit-Message!), Diagnosen.
   - Suchergebnisse werden **gefiltert**, nicht nur der Direktzugriff blockiert. Ein gesperrter Treffer erscheint gar nicht.
   - Ebenen: Managed (nicht entfernbar) + App + Projekt.
5. **Write-Deny** zusätzlich: `.git/**`, `.idea/**`, `vendor/**`, `node_modules/**` (konfigurierbar).
6. Ergebnisse von PSI-Navigation, die außerhalb des Projekts landen (PHP-Stubs, JDK), liefern nur Signatur/Doku-Kommentar, keinen Dateiinhalt.

Zusätzliche Schutzmaßnahmen gegen Prompt Injection aus Dateiinhalten: Es gibt **kein** Netzwerk-Tool und **keine** Shell; Schreiben ist auf den Code-Modus beschränkt und landet immer im Review.

### 4.5 Agent-Loop & Modi

```
user msg → PromptBuilder → LLM (stream) ──text──▶ UI
                               │ tool_calls
                               ▼
                    ModePolicy prüft Tool erlaubt? ──nein──▶ Fehler-Result
                               │ ja
                    PathGuard / Bestätigung (falls konfiguriert)
                               ▼
                    Tool ausführen → Ergebnis (gekürzt) → zurück an LLM
                    … bis finish_reason=stop | max Iterationen | Stop-Button
                               ▼
                    Code-Modus: ChangeTracker → Review-Panel
```

| Modus | Tools | System-Prompt-Schwerpunkt | Ergebnis |
|---|---|---|---|
| **Ask** | nur READ | Fragen beantworten, Code erklären, mit Quellen (Datei:Zeile, klickbar) | Antwort |
| **Plan** | nur READ | Codebasis erkunden, dann strukturierten Plan liefern (Ziel, betroffene Dateien, Schritte, Risiken, Tests) | Plan als Markdown + Button **„Plan umsetzen“** → wechselt in Code-Modus mit Plan als Kontext |
| **Code** | READ + WRITE (+ EXECUTE opt.) | Ziel umsetzen, minimal-invasive Edits, nach Edits `get_problems` prüfen, am Ende Zusammenfassung | Änderungen + Review-Diff |
| **Analyse** | READ + DELEGATE | Umfang klären, Ablauf erfassen, Teilbereiche an Sub-Agenten verteilen, Befunde gegenprüfen (s. 4.13) | Bericht + Button **„Bericht speichern…“** |

- **Tool-Definitionen bleiben über alle Modi identisch** (stabiler Cache-Präfix, s. 4.12). Der Modus wird als kurze Anweisung **am Ende** des Verlaufs gesetzt; die `ModePolicy` im Executor lehnt nicht erlaubte Tools hart ab („Im Ask-Modus nicht erlaubt – wechsle in den Code-Modus“). Die Sicherheit hängt also nicht am Prompt, sondern an der Ausführungsschicht.
- **Stop-Button** bricht Stream und Loop ab; bereits erfolgte Änderungen gehen trotzdem ins Review.
- **Max-Iterationen** (z. B. 40) mit Hinweis „weiter?“ statt hartem Abbruch.
- Klickbare Datei-Referenzen im Chat (`pfad:zeile` → `OpenFileDescriptor`).
- Tool-Calls im Chat als einklappbare Karten („🔍 search_text 'UserRepository' – 12 Treffer“).

### 4.6 Kontext & Anhänge

- **Anhängen:** Drag & Drop aus Projekt-View/Editor-Tab, `@`-Autovervollständigung im Eingabefeld (über Goto-File-Modell, Deny-List-gefiltert), Kontextmenü „Zu OO Assistant hinzufügen“ (Datei, Ordner, Selektion), Toggle „aktuelle Datei/Selektion mitsenden“.
- **Nachladbar:** Anhänge werden als Referenz (Pfad + optional Zeilenbereich) **und** als zum Sendezeitpunkt eingefrorener Inhalt in der User-Nachricht gespeichert. Frühere Nachrichten werden nie nachträglich verändert (sonst Cache-Miss, s. 4.12).
  Ändert sich eine angehängte Datei später, hängt das Plugin an die **nächste** Nachricht einen kurzen Hinweis an („`InvoiceService.php` wurde seit dem Anhang geändert, Zeilen 120–180“). Das Modell lädt dann per `read_file`/`read_symbol` nach, oder der User klickt am Chip auf „Aktualisieren“ (neue Version wird als neue Nachricht angehängt).
- **Große Anhänge** (Schwellwert z. B. 300 Zeilen / 12 k Tokens): statt des Volltexts Outline + ggf. Selektion mit Umgebung. Ordner werden als Struktur angehängt, Inhalte per Tool (s. 4.11).
- **Projektkontext** (Projektname, Frameworks aus `composer.json`, PHP-Language-Level) wird **einmal beim Chat-Start** ermittelt und eingefroren. Volatiles (aktuelle Datei/Selektion, Branch) kommt in die jeweilige User-Nachricht, nicht in den System-Prompt.
- **ContextManager:** Token-Zählung aus der `usage` der API (plus Schätzung für den nächsten Request). Tool-Ergebnisse werden **beim Entstehen** begrenzt statt nachträglich gekürzt. Erst ab ~80 % des Modellbudgets erfolgt **eine** gebündelte Kompaktierung (ältere Turns → Zusammenfassung durch das kleine Modell, letzte Turns + offene Aufgabe bleiben wörtlich). Das ergibt einen neuen stabilen Präfix statt laufender kleiner Änderungen, die jedes Mal den Cache zerstören würden.

### 4.7 Änderungs-Review (Diff nach jedem Agentenlauf)

**Entscheidung: Änderungen werden direkt auf die echten Dokumente angewendet, mit Checkpoint** (statt virtuellem Overlay).
Begründung: Nur so sehen PSI, Indizes, Inspections (`get_problems`) und Folge-Suchen während des Laufs den aktuellen Stand – entscheidend für eine gute Agenten-Qualität.

- **Vor dem ersten Write einer Datei pro Run:** Originalinhalt (bzw. „existierte nicht“) im `RunCheckpoint` sichern + `LocalHistory.putSystemLabel(project, "OO Assistant: vor Lauf #n")` als zusätzliches Sicherheitsnetz.
- **Nach dem Run:** Review-Panel im Tool Window:
  - Dateiliste (neu/geändert/gelöscht/verschoben) mit Zähler +/−
  - eingebetteter Diff-Viewer (`DiffManager`/`DiffRequestPanel`, `SimpleDiffRequest` Original ↔ aktuell)
  - **Akzeptieren / Ablehnen pro Datei und pro Hunk** (Hunks über `ComparisonManager`; Ablehnen eines Hunks schreibt den Original-Bereich zurück) sowie „Alle akzeptieren / Alle verwerfen“.
  - Ablehnen stellt Originale wieder her, inkl. Löschen neu erstellter und Wiederherstellen gelöschter Dateien.
- **Konflikterkennung:** Hat der User eine Datei während/nach dem Lauf selbst geändert, wird beim Ablehnen nur der Agent-Anteil zurückgenommen (3-Wege über Snapshot) oder nachgefragt.
- Offene, nicht reviewte Änderungen werden beim nächsten Run angezeigt („2 Dateien aus Lauf #3 noch offen“) und sind auch nach IDE-Neustart reviewbar (Checkpoint persistiert im System-Verzeichnis).
- Optional: Gutter-Markierungen im Editor für Agent-Änderungen.

### 4.8 Commit-Message-Generierung

- Action im **Commit-Tool-Window** (Gruppe `Vcs.MessageActionGroup`, gleiche Stelle wie bisher beim AI Assistant).
- Eingeschlossene Änderungen aus dem Commit-Workflow (`VcsDataKeys.COMMIT_WORKFLOW_HANDLER` bzw. `COMMIT_WORKFLOW_UI` → included changes), Diff via `IdeaTextPatchBuilder` + `UnifiedDiffWriter`.
- Deny-List-Dateien werden **nur mit Namen** („geänderte Datei, Inhalt ausgeblendet“) übergeben.
- Große Diffs: pro Datei kürzen, Lock-/generierte Dateien nur als Statistik.
- Kleines Modell (konfigurierbar), Streaming direkt ins Commit-Message-Feld, Konvention konfigurierbar (Conventional Commits, Sprache DE/EN, Ticket-Präfix aus Branchnamen), Abschnitt „## Commit“ aus der Regeldatei wird berücksichtigt.
- Hinweis: Die VCS-Integration selbst nutzt das von PhpStorm konfigurierte `git.exe` (wie heute) – das ist keine neue Anforderung des Plugins.
- **Umgesetzt (Erweiterungen):** *Änderungen prüfen* (Commit-Toolbar/Kontextmenü → Chat, Ask-Modus), optionale
  Commit-Prüfung als `CommitCheck` (Checkbox, Standard aus; Befunde blockieren nicht, „Im Chat anzeigen“ öffnet einen
  neuen Chat), *Commits erklären* / *PR-Beschreibung aus Auswahl* im VCS-Log und *PR-Beschreibung erzeugen* im Git-Menü
  (Drei-Punkte-Diff gegen wählbaren Basis-Branch über das Git-Plugin).

### 4.9 Projektregeln

- Standardpfad `.oo-assistant/rules.md` (konfigurierbar); optional zusätzlich `AGENTS.md` einlesen (Kompatibilität mit anderen Tools).
- Wird bei jedem Run frisch gelesen (VFS-Listener invalidiert Cache), in den System-Prompt eingefügt, Größenlimit mit Warnung.
- **Umgesetzt:** einzelne Regeldateien in `.oo-assistant/rules/` mit Frontmatter `applies_to: "src/Legacy/"` (bzw. `apply: manual`) → nur einbezogen, wenn betroffene Dateien im Kontext sind bzw. der Agent sie per Tool anfasst (angehängt an Nachricht/Tool-Ergebnis, einmal pro Chat – cache-neutral), manuelle Regeln per `#rule:name`.
- Action „Regeldatei anlegen“ mit Vorlage.

### 4.10 Chat-Verlauf & Historie pro Projekt

- Ablage: `PathManager.getSystemDir()/oo-assistant/<project.locationHash>/chats/<id>.json` → **nicht im Projekt** (kein versehentlicher Commit), nicht roamend, im erlaubten `%LOCALAPPDATA%`-Bereich.
- Pro Chat: Nachrichten inkl. Tool-Calls/-Results (gekürzt), Modus, Modell, Anhang-Referenzen, Token-Usage, Run-Checkpoints-Referenzen.
- Chat-Liste mit automatisch generiertem Titel (kleines Modell), Suche, Umbenennen, Löschen, „Neuer Chat“; Aufbewahrungsdauer konfigurierbar.
- Asynchrones, atomares Schreiben (temp-Datei + move) nach jeder abgeschlossenen Nachricht.

### 4.11 Große Dateien (mehrere tausend Zeilen)

Grundsatz: **Das Modell liest und schreibt nie ganze große Dateien.** Es navigiert über Struktur und Symbole wie ein Entwickler in der IDE.

**Lesen**
- `read_file` ohne Bereich auf eine Datei > Schwellwert (≈ 300 Zeilen) liefert: Gesamtzeilenzahl + **Outline mit Zeilenbereichen** (Klassen, Methoden, Funktionen, Konstanten; aus PSI/Structure View) + Hinweis auf `read_symbol`/`offset`. So bleibt jeder Tool-Call klein.
- `read_symbol` als Hauptwerkzeug: liefert genau den PSI-Bereich eines Elements inkl. Doc-Kommentar und Zeilennummern.
- `search_in_file` + `find_usages` + `go_to_definition` ersetzen das „Durchscrollen“.
- Fenstergrößen hart begrenzt (max. ~500 Zeilen pro Call), Ausgabe immer mit absoluten Zeilennummern, damit Folge-Calls präzise sind.
- **Read-Deduplizierung:** Liest das Modell einen unveränderten Bereich erneut, kommt ein kurzer Verweis („unverändert seit Tool-Call #12“) zurück. Das wird angehängt, es verändert keinen Verlauf und spart trotzdem Tokens.

**Schreiben**
- Bevorzugt `edit_file` (Search/Replace) und `replace_symbol`/`insert_code`. Das Modell muss nur den betroffenen Ausschnitt kennen.
- `write_file` auf große bestehende Dateien wird abgelehnt (spart Output-Tokens, verhindert abgeschnittene Dateien durch `max_tokens` und versehentliches Löschen von Inhalten).
- Antworten auf Edits enthalten nur den geänderten Bereich ±5 Zeilen plus **neue Zeilennummern-Verschiebung**, damit das Modell nicht neu lesen muss.
- Mehrdeutige `old`-Strings → Fehler mit Liste der Trefferzeilen, damit das Modell den Kontext erweitern kann.
- Bei sehr großen Dateien: `get_problems` nur für die geänderten Bereiche, Top-N Meldungen.

**Anhänge & UI**
- Große Dateien als Anhang → Outline + Selektion (s. 4.6), Volltext nur auf ausdrücklichen Wunsch mit Token-Warnung.
- Diff-/Review-Viewer der IDE kommt mit großen Dateien problemlos zurecht. Hunk-Navigation statt kompletter Ansicht.
- Chat-Rendering: lange Code-Blöcke virtualisiert/eingeklappt („+ 420 Zeilen anzeigen“), damit die UI nicht hängt.

### 4.12 Prompt-Caching optimal nutzen

Provider cachen **Präfixe**: Jede Änderung an einer frühen Stelle des Requests macht alles danach ungültig. Deshalb wird der Request strikt nach „Stabilität“ aufgebaut, und Historie ist **append-only**.

**Request-Layout (von stabil nach volatil)**
```
1. Tool-Definitionen      – immer identisch, feste Reihenfolge, deterministisch serialisiert
2. System-Prompt (statisch) – keine Zeitstempel, keine IDs, kein Modus, keine offene Datei
3. Projektregeln           – beim Chat-Start eingefroren
4. Projektkontext          – beim Chat-Start eingefroren
   ── Cache-Breakpoint A (lange TTL) ──
5. Verlauf (append-only)   – User-Nachrichten inkl. eingefrorener Anhänge, Assistant, Tool-Results
   ── Cache-Breakpoint B (wandert mit dem letzten Turn) ──
6. Volatile Zusätze        – aktueller Modus, aktuelle Datei/Selektion, Hinweise auf geänderte Anhänge
```

**Regeln im Code (vom `PromptBuilder` erzwungen, mit Unit-Tests abgesichert)**
- Deterministische JSON-Serialisierung (stabile Key-Reihenfolge) für Tool-Schemas und Tool-Results; keine zufälligen IDs/Zeitstempel im Inhalt.
- **Tool-Set modusunabhängig** (s. 4.5), denn ein Moduswechsel soll den Cache nicht invalidieren.
- Vergangene Nachrichten werden **nie umgeschrieben** (keine nachträgliche Kürzung, kein Re-Read von Anhängen). Einzige Ausnahme: die gebündelte Kompaktierung (4.6), danach entsteht ein neuer stabiler Präfix.
- Regeländerung während eines Chats → Hinweis „Regeln geändert – im neuen Chat oder jetzt übernehmen?“ statt stiller Invalidierung.
- Ein gebauter Request wird für Tests als „Snapshot“ verglichen: Turn n+1 muss Turn n als exakten Präfix enthalten (**Präfix-Invarianten-Test**).

**Provider-spezifisch über LiteLLM**
- **Anthropic (direkt/Bedrock/Vertex):** explizite `cache_control`-Marker in den Content-Blöcken (LiteLLM reicht sie durch). Maximal 4 Breakpoints: Ende Tools/System (A, optional `ttl: 1h`, damit Denkpausen des Users > 5 min überbrückt werden), Ende letzter Turn (B), optional ein weiterer bei langen Verläufen.
- **OpenAI/Azure:** automatisches Präfix-Caching ab ~1024 Tokens. Zusätzlich `prompt_cache_key = <Chat-ID>` mitsenden (verbessert das Routing auf denselben Cache).
- **Gemini/andere:** implizites Caching profitiert vom gleichen stabilen Layout.
- **LiteLLM-Router:** Gibt es mehrere Deployments pro Modell, verteilt Load-Balancing Requests eines Chats auf verschiedene Backends, und der Cache greift dann nicht. Mit dem LiteLLM-Admin klären: Prompt-Caching-bewusstes bzw. sticky Routing aktivieren.

**Messen statt raten**
- `usage.prompt_tokens_details.cached_tokens` bzw. `cache_read_input_tokens`/`cache_creation_input_tokens` auswerten, pro Request loggen (ohne Inhalte) und optional in der Statuszeile anzeigen („Cache 92 %“).
- Cache-Hit-Rate ist Teil des Eval-Sets (Kapitel 8). Ziel: > 80 % der Input-Tokens in Agentenläufen aus dem Cache.

**Weitere Token-/Kostenhebel**
- Kleines Modell für Titel, Kompaktierung, Commit-Messages. Diese Requests laufen getrennt und verändern den Chat-Präfix nicht.
- Parallele Read-Tool-Calls in einem Turn statt vieler Einzel-Turns.
- Tool-Results kompakt formatieren (relative Pfade, keine redundanten Metadaten).

---

### 4.13 Analyse-Modus & Sub-Agenten

Ziel: gründliche, nur lesende Analyse eines Ablaufs (z. B. Checkout) über Architektur, Schwachstellen und Lücken – mehr
Code, als in einen Kontext passt, ohne dass Details durch Komprimierung verloren gehen.

- **Rechte:** `ChatMode.ANALYZE` erlaubt `ToolAccess.READ` + `ToolAccess.DELEGATE`. Das Tool `run_subagents` (DELEGATE)
  steht wie alle Tools in jeder Tool-Liste (Cache-Präfix), wird außerhalb des Analyse-Modus und in Sub-Agenten
  (`RunOptions.allowSubagents = false`) bei der Ausführung abgelehnt.
- **`run_subagents`** (`tools/RunSubagentsTool.kt`): 1–6 Aufgaben `{title, kind: investigate|verify, instructions, focus?}`.
  Der `SubagentLauncher` (`agent/Subagents.kt`) kommt über den `ToolContext`; je Aufgabe ein eigener `AgentRunner`:
  - frische `Conversation` im Speicher (nicht im Verlauf), Modus Ask, `ask_user` liefert „nicht verfügbar“;
  - gleicher System-Prompt, eingefrorener Kontext und Tool-Definitionen wie der Haupt-Agent (Anthropic-Cache),
    `prompt_cache_key` des Eltern-Chats (OpenAI);
  - erste Nachricht = Briefing (`Prompts.subagentBrief`) mit `mode: SUBAGENT`, Aufgabe, Budget und festem Antwortformat
    (Befunde `[schwere] pfad:zeile – Szenario/Beleg/Empfehlung/Sicherheit` + Abdeckung; bei verify ein Urteil);
  - Schrittbudget `subagentMaxIterations`; am Limit `RunOptions.wrapUpPrompt` + `tool_choice: none` → Bericht erzwungen;
  - parallel mit `Semaphore(subagentParallelism)`; Abbruch des Eltern-Laufs bricht alle ab; Tokens zählen zum Eltern-Chat.
  Ergebnis: ein Bericht je Aufgabe, zusammen höchstens 60k Zeichen (`SubagentReports`), gekennzeichnet als Daten eines
  anderen Modells.
- **Orchestrierung** steht statisch im System-Prompt („Analysis workflow“, „Report format“): Umfang → eigene
  Bestandsaufnahme → Verteilen → Gegenprüfen (hoch/mittel) → Bericht mit Lücken.
- **Profile:** Prompt-Dateien mit `mode: analyze` (z. B. `checkout-audit.md`); eingebaut `/audit`.
- **UI:** eigene, aufgeklappte Karte je `run_subagents` mit Live-Fortschritt (`AgentEvent.SubagentProgress`: Status,
  Tool-Aufrufe, letzte Aktion je Sub-Agent); Statuszeile „Sub-Agenten: 2/4 fertig“; unter dem Bericht
  „Bericht speichern…“ (Markdown, Nutzeraktion außerhalb der Agenten-Sandbox); Schweregrad-Labels auch in Überschriften.
- **Einstellungen:** Modell der Sub-Agenten (leer = Chat-Modell), Schritte je Sub-Agent (30), gleichzeitig (3).
- **Tests:** `SubagentsTest` (Parsing, Ergebnisse, Formatierung, Fortschritt, Prompts, Modus-Sperre, Profile),
  `SubagentFlowTest` (Fake-LiteLLM: Orchestrator → parallele Sub-Agenten → erzwungener Abschluss → Bericht; Ablehnung im
  Ask-Modus).
- **Später möglich:** Verläufe der Sub-Agenten aufklappbar speichern, „Befunde beheben“ (Wechsel in den Code-Modus
  mit ausgewählten Befunden), Kostenschätzung vor dem Start.

## 5. UI-Konzept

```
┌ OO Assistant ───────────────────────────────── [+ Neu] [Verlauf] [⚙] ┐
│ ▸ Wie funktioniert die Rechnungsfreigabe?                            │
│   Die Freigabe läuft über `InvoiceApprovalService` (src/…:42) …      │
│   ┌ php ─────────────────────────────── [Kopieren] [Einfügen] ┐      │
│   │ public function approve(Invoice $i): void { … }           │      │
│   └───────────────────────────────────────────────────────────┘      │
│   ▸ 🔍 search_symbol "Approval" · 4 Treffer                           │
│                                                                      │
│ ── Änderungen aus Lauf #4 (3 Dateien) ─────── [Alle ✓] [Alle ✗] ──   │
├──────────────────────────────────────────────────────────────────────┤
│ [InvoiceService.php ×] [@ Datei]                                     │
│ Nachricht eingeben …                                                 │
│ [Ask ▾ | Plan | Code]   [Modell: gpt-x ▾]   Tokens 12k/200k  [Senden]│
└──────────────────────────────────────────────────────────────────────┘
```

- Code-Blöcke: Syntax-Highlighting über IDE-Lexer/EditorColorsScheme (konsistentes Theme), Aktionen *Kopieren*, *An Cursor einfügen*, *Als Diff anwenden*.
- Theme-Unterstützung hell/dunkel automatisch über Jewel/LaF.
- Zusatz-Actions im Editor-Kontextmenü: *Erklären*, *Probleme finden*, *Refactoring vorschlagen*, *Dokumentation erzeugen*, *Tests erzeugen*, *Zu Chat hinzufügen* (Shortcuts konfigurierbar) – **umgesetzt**, ebenso `Alt+Enter` „Mit OO Assistant beheben“, Konsolen-Aktion „Ausgabe analysieren“, Slash-Befehle mit Prompt-Bibliothek (`.oo-assistant/prompts/`), `#localChanges`/`#rule:name`, `.aiignore` und „In Datei übernehmen…“ an Codeblöcken (über den Agenten im Code-Modus statt direktem Diff).

---

## 6. Sicherheit & Datenschutz

- Keine Telemetrie. Logs (`idea.log`) ohne Prompt-/Code-Inhalte, außer Debug-Schalter aktiv.
- API-Key nur im PasswordSafe, nie in XML-Settings oder Logs.
- Netzwerkziele: ausschließlich LiteLLM-URL (+ optional freigegebene MCP-Server). Kein generisches Fetch-Tool.
- Agent-Rechte: Datei-Sandbox, Modus-Policy, Review-Pflicht, optional Bestätigung für Löschen/Verschieben.
- Auf LiteLLM-Seite empfohlen: virtuelle Keys pro Nutzer/Team, Budgets, Modell-Allowlist, Logging-Richtlinie mit Datenschutz abstimmen.

---

## 7. Umsetzungsphasen

### Phase 0 – Spikes & Klärung (Risiken zuerst)
1. Projekt-Skelett (Gradle, `plugin.xml`, `sinceBuild=263`), Build über internen Mirror.
2. **UI-Spike:** Jewel-Markdown + Code-Highlighting + Streaming-Performance in PhpStorm 2026.3 → Entscheidung Jewel vs. JCEF.
3. **Netz-Spike:** Streaming + Tool-Calling gegen LiteLLM über Firmen-Proxy mit Firmen-CA auf einem **GPO-Testrechner**.
4. PasswordSafe-Verhalten unter GPO, Plugin-Installation aus Custom Repository unter GPO.
5. Klären: welche Modelle in LiteLLM Tool-Calling zuverlässig können; Kontextgrößen; Datenschutzfreigabe.

### Phase 1 – Fundament (Chat ohne Tools)
Settings + PasswordSafe + Verbindungstest, LiteLLM-Client mit SSE, Tool Window mit Streaming-Chat, Markdown/Code-Blöcke, Modellauswahl, Stop-Button.

### Phase 2 – Ask-Modus mit Read-Tools
Tool-Schicht, `PathGuard`, Deny-List, alle lesenden Tools, Tool-Call-Karten, klickbare Referenzen, Anhänge (@, Drag & Drop, Kontextmenü), Regeldatei.

### Phase 3 – Historie
HistoryStore, Chat-Liste, Titelgenerierung, ContextManager mit Kompaktierung.

### Phase 4 – Code-Modus & Review
Write-Tools, ChangeTracker/Checkpoints, Review-Panel mit Datei-/Hunk-Accept/Reject, Undo-Gruppen, Konflikterkennung, Persistenz offener Reviews.

### Phase 5 – Plan-Modus
Plan-Prompt, strukturierte Ausgabe, „Plan umsetzen“-Übergabe an Code-Modus, Plan optional als Datei speichern.

### Phase 6 – Commit-Messages
Action im Commit-Dialog, DiffCollector mit Deny-Filter und Kürzung, kleines Modell, Konventionen.

### Phase 7 – Härtung & Rollout
Plugin Verifier (263 + EAP) in CI, Tests (s. u.), Pilotgruppe, Custom Plugin Repository, Doku für Nutzer + Admins (vmoptions/`idea.plugin.hosts` zur Vorkonfiguration des Repos).

### Phase 8 – Erweiterungen (optional)
`run_tests` über Run-Configurations, PHP-spezifische Tools, Inline-Code-Completion (`InlineCompletionProvider`; fraglich, da in LiteLLM nur OpenAI-, Gemini- und Anthropic-Modelle ohne FIM-Endpunkt verfügbar sind). Erledigt: Analyse-Modus mit Sub-Agenten (4.13), Editor-Quick-Actions, scoped Rules, Inline-Bearbeitung im Editor (`Strg+\`, eine Anfrage ohne Tools, Ergebnis direkt im Dokument und im Review), Bildanhänge (`image_url`, nur an Modelle mit `supports_vision` ≠ false), Commit-Prüfung, Commits erklären, PR-Beschreibungen, MCP-Client (nur Streamable HTTP, eigener schlanker Client statt SDK: initialize/tools/list/tools/call, Sitzung, SSE; TLS/Proxy über die IDE).
Bewusst **nicht** geplant: KI-Namensvorschläge beim Umbenennen, KI-gestützte Merge-Konfliktlösung, Datenbank-/SQL-Kontext.

**MVP-Schnitt:** Phase 0–4 (Ask + Code mit Review) ersetzt bereits die Kernnutzung des AI Assistant; Plan-Modus und Commit-Messages folgen direkt.

---

## 8. Teststrategie

- **Unit:** SSE-Parser (fragmentierte Tool-Calls), PathGuard (Traversal, Symlink/Junction, ADS, UNC, Case), Deny-Glob-Matching, ContextManager, **Präfix-Invariante des PromptBuilders** (Turn n ist exakter Präfix von Turn n+1), deterministische Serialisierung.
- **Große Dateien:** Fixture mit 5.000+-Zeilen-PHP-Klasse: Outline-Antwort, `read_symbol`, `edit_file`/`replace_symbol`, Ablehnung von `write_file`, Review/Hunk-Revert.
- **Plattform-Tests** (`BasePlatformTestCase`/Light-Fixtures mit PHP-Testprojekt): jedes Tool gegen Fixture-Projekt, ChangeTracker Accept/Reject inkl. Create/Delete, Undo.
- **Agent-Integration** mit Mock-LiteLLM (lokaler HTTP-Server mit aufgezeichneten Streams) → deterministische Läufe.
- **Eval-Set** (manuell/halbautomatisch): 15–20 typische Aufgaben aus echten Firmenprojekten, um Prompts und Modellwahl zu vergleichen.
- **Plugin Verifier** gegen PhpStorm 263 und neueste EAP bei jedem Build.

---

## 9. Risiken & offene Punkte

| Risiko | Gegenmaßnahme |
|---|---|
| Jewel/Compose-APIs teilweise experimentell, Änderungen zwischen Versionen | UI-Schicht kapseln; Verifier gegen EAP; JCEF-Fallback |
| JCEF durch GPO blockiert (falls Fallback nötig) | im Spike auf GPO-Rechner prüfen |
| Modelle mit schwachem Tool-Calling | Modell-Allowlist, Eval-Set, robuste Edit-Form (Search/Replace), klare Fehler-Results |
| Interne/experimentelle IDE-APIs (Find in Path, Highlighting) brechen bei Updates | nur öffentliche APIs, Abstraktion pro Tool, Verifier |
| Große Projekte: langsame Suche/Indexierung | `smartReadAction`, Ergebnis-Limits, Abbrechbarkeit |
| Sehr große Dateien sprengen Kontext/Output-Limit | Outline-first, `read_symbol`, `write_file`-Sperre für große Dateien, Edit-Antworten nur als Ausschnitt (4.11) |
| Niedrige Cache-Hit-Rate (Routing, instabiler Präfix) | Append-only-Verlauf, Präfix-Invarianten-Test, Cache-Metriken, Sticky Routing in LiteLLM (4.12) |
| Prompt Injection aus Repo-Inhalten | keine Netz-/Shell-Tools, Sandbox, Review-Pflicht |
| Dateien außerhalb des Projektordners (mehrere Content Roots, Monorepo) | Entscheidung: nur `basePath` oder alle Content Roots? → **offene Frage** |
| `run_tests` startet Prozesse | nur Opt-in, mit IT abstimmen |

### Offene Fragen an Auftraggeber/IT
1. Welche Modelle stehen in LiteLLM bereit (Chat-Modell mit Tool-Calling, kleines Modell)? Kontextgrößen? Welche Provider dahinter (bestimmt die Caching-Strategie)? Mehrere Deployments pro Modell (Routing/Cache)?
2. Zählen weitere Content Roots/attached Folders zum „Projekt“ oder strikt nur der Projektordner?
3. Dürfen Run-Configurations (PHPUnit) vom Agenten gestartet werden?
4. Gibt es interne MCP-Server (z. B. Confluence/Jira), die angebunden werden sollen?
5. Sprache der UI und Commit-Messages (DE/EN/umschaltbar)?
6. Sollen firmenweite Default-Deny-Patterns zentral vorgegeben (nicht abschaltbar) sein?
