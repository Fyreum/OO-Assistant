# OO-Assistant

Interner KI-Coding-Assistent für PhpStorm (ab 2026.3, Build 263) als Ersatz für den JetBrains AI Assistant.
Alle Modellanfragen gehen ausschließlich an den firmeninternen LiteLLM-Proxy; alle Agentenfunktionen
laufen über IDE-APIs (kein Terminal, keine PowerShell, keine externen Prozesse).

Der vollständige Entwurf steht in [PLAN.md](PLAN.md).

## Funktionen

- **Chat** mit Streaming, Markdown und Codeblöcken (Syntax-Highlighting, Kopieren, an Cursor einfügen).
- **Modi:** *Ask* (Fragen + lesende Tools), *Plan* (Umsetzungsplan + lesende Tools, Button „Plan umsetzen“),
  *Code* (Implementierung + schreibende Tools).
- **Reasoning-Aufwand:** Auswahl neben dem Modell (Vorgabe „Standard“ = nichts senden, Vorgabe des Modells).
  Angeboten werden nur Stufen, die das Modell unterstützt – aus der LiteLLM-Modellinfo (`supports_reasoning`,
  `supports_<stufe>_reasoning_effort`) bzw. bekannten Modellfamilien (GPT-5.x, o-Serie, Claude ≥ 3.7, Gemini ≥ 2.5).
  Gesendet wird `reasoning_effort`; bei Claude werden Thinking-Blöcke in Tool-Schleifen korrekt zurückgegeben.
- **Anhänge:** Dateien/Ordner/Auswahl per `@`, Drag & Drop, Kontextmenü „Zum Chat hinzufügen“
  (`Strg+Alt+Shift+A`). Geänderte Anhänge werden beim nächsten Senden automatisch neu eingelesen.
- **Tools** (in-process, nur innerhalb des Projektordners): Datei-Outline/Fenster/Symbol lesen, Suche im Index
  (Text, Symbole, Usages, Implementierungen, Definitionen), IDE-Probleme, Such-/Ersetz-Edits, Symbol ersetzen,
  Refactoring-Rename, Formatieren, Anlegen/Verschieben/Löschen (mit Bestätigung), PHP-Klasseninfo und
  Typhierarchie, VCS-Status/Diff.
- **Rückfragen** (`ask_user`, in allen Modi): Das Modell kann 1–4 Fragen mit Antwortoptionen stellen. Die Fragen
  erscheinen über dem Eingabefeld (Optionen per Klick oder Taste 1–n, Mehrfachauswahl, eigene Antwort im Textfeld,
  „Überspringen“); der Lauf wartet so lange. Fragen und Antworten bleiben im Verlauf sichtbar.
- **Große Dateien:** Outline zuerst, gezieltes Nachladen per Zeilenfenster oder Symbol, Edits per Such/Ersetz
  statt Komplett-Überschreiben.
- **Review:** Nach jedem Agentenlauf alle Änderungen im Tab „Änderungen“ als Diff – pro Datei, pro Hunk oder
  komplett übernehmen/verwerfen. Zusätzlich Local-History-Label vor jedem Lauf.
- **Commit-Message** aus dem Diff der ausgewählten Änderungen mit dem kleinen Modell (Button im Commit-Dialog).
- **Projektregeln** aus Markdown (`.oo-assistant/rules.md`, optional `AGENTS.md`).
- **Chat-Verlauf** pro Projekt (lokal im IDE-Systemverzeichnis, mit Aufbewahrungsfrist).
- **Kontext-Komprimierung** (angelehnt an Codex/Claude Code, die T3 Code ansteuert): Ab der eingestellten Schwelle
  (Standard 80 % des Kontextfensters abzüglich Antwort-Reserve) fasst das kleine Modell (z. B. Haiku) den älteren
  Verlauf strukturiert zusammen. Wörtlich erhalten bleiben der laufende Turn, frühere Nutzernachrichten (bis ~20k Tokens)
  und die Liste gelesener/geänderter Dateien. Meldet der Provider einen Kontextüberlauf, wird einmal komprimiert und
  erneut gesendet. Manuell per Button oder `/compact [Fokus]`; im Chat markiert eine aufklappbare Grenze die Zusammenfassung.
- **Prompt-Caching:** stabiler Prompt-Präfix, Anthropic-Cache-Breakpoints bzw. OpenAI `prompt_cache_key`,
  einmalige Kompaktierung statt laufender Kürzung; Cache-Trefferquote wird im Chat angezeigt.

## Bauen

Voraussetzungen: JDK-Toolchain 25 (wird über Gradle/foojay bezogen) und Zugriff auf die JetBrains-/Maven-Repos
(ggf. über den internen Repository-Mirror).

```bash
# gegen eine lokal installierte PhpStorm-Instanz bauen (empfohlen, kein IDE-Download)
./gradlew buildPlugin -PplatformLocalPath="C:/Users/<user>/AppData/Local/Programs/PhpStorm"

# Tests + Plugin Verifier
./gradlew test verifyPlugin -PplatformLocalPath="..."

# Sandbox-IDE mit installiertem Plugin starten (manueller Test)
./gradlew runIde -PplatformLocalPath="..."
```

Ohne `-PplatformLocalPath` wird PhpStorm `2026.3` aus den JetBrains-Repositories geladen.
Ergebnis: `build/distributions/OO-Assistant-<version>.zip`.

## Verteilung (intern, ohne Marketplace)

- **Manuell:** *Settings → Plugins → ⚙ → Install Plugin from Disk…* und die ZIP auswählen.
- **Zentral:** ZIP auf einem internen Webserver ablegen und eine `updatePlugins.xml` bereitstellen:

  ```xml
  <plugins>
    <plugin id="oo.assistant" url="https://intern.example/plugins/OO-Assistant-0.1.0.zip" version="0.1.0">
      <idea-version since-build="263"/>
    </plugin>
  </plugins>
  ```

  Die URL wird unter *Settings → Plugins → ⚙ → Manage Plugin Repositories* eingetragen oder per
  `idea.plugin.hosts` (z. B. in einer verteilten `idea.properties`) vorgegeben. Updates erscheinen dann wie
  normale Plugin-Updates.

## Einrichtung

1. *Settings → Tools → OO-Assistant*: LiteLLM-URL und API-Key eintragen, „Verbindung testen“.
   URL und Key werden im Passwortspeicher der IDE (PasswordSafe) abgelegt, nicht in Konfigurationsdateien.
2. Kleines Modell (Titel, Kompaktierung, Commit-Messages) auswählen. Das Chat-Modell wird direkt in der
   Eingabeleiste des Chats gewählt (mit Suchfilter); die letzte Wahl gilt als Vorgabe für neue Chats.
   Daneben wird der Reasoning-Aufwand gewählt (Standard: „Standard“); er gilt pro Chat.
3. Optional Schriftgrößen (Chat/Code, Abschnitt „Darstellung“), Cache-Modus, Token-Limits, Deny-Listen und
   Commit-Konventionen anpassen. Schriftgrößen wirken sofort auf offene Chat-Fenster.
4. *Settings → Tools → OO-Assistant → Projekt*: Pfad der Regeldatei, projektspezifische Deny-Listen.
5. Tool Window **OO-Assistant** (rechts) öffnen. Regeldatei über *Tools → OO-Assistant: Projektregeln öffnen*
   anlegen.

Netzwerk: Der Client nutzt die Proxy- und Zertifikatseinstellungen der IDE
(*Settings → Appearance & Behavior → System Settings → HTTP Proxy* bzw. *Server Certificates*).

## Sicherheit

- Zugriffe nur innerhalb des Projektordners; Pfade werden normalisiert und gegen Symlinks/Junctions,
  UNC-Pfade, Alternate Data Streams und reservierte Gerätenamen geprüft.
- **Deny-Liste** (gitignore-Syntax, global + pro Projekt), z. B. `.env`, `*.pem`, `*.key`, `secrets/`.
  Gesperrte Dateien sind für das Modell weder lesbar noch in Suchergebnissen sichtbar; im Commit-Diff
  erscheint nur der Dateiname.
- **Schreibsperre** (z. B. `vendor/`, `node_modules/`). Fest eingebaut und nicht aufhebbar:
  `.git/`, `.idea/`, `.run/`, `*.run.xml`, `.oo-assistant/` sowie die konfigurierte Regeldatei –
  damit kann der Agent weder File Watcher, Startup-Tasks oder Run-Konfigurationen anlegen
  (die IDE würde sonst Prozesse starten) noch sich dauerhafte Anweisungen in die Regeln schreiben.
- Deny-/Schreibsperr-Ebenen (fest eingebaut, global, Projekt) werden getrennt ausgewertet:
  `!muster` hebt nur Muster derselben Ebene auf – ein Repository kann globale Sperren nicht aushebeln.
- Regeldatei und `AGENTS.md` werden durch die Sandbox gelesen; `AGENTS.md` ist standardmäßig aus
  (nur für vertrauenswürdige Repositories aktivieren).
- Modellantworten werden ohne Roh-HTML und ohne Bilder gerendert (kein Nachladen externer
  Ressourcen); externe Links öffnen erst nach Bestätigung.
- Schreibende Tools nur im Code-Modus; destruktive Aktionen mit Bestätigungsdialog.

### Minimal-invasiver Betrieb

Das Plugin selbst startet keine Prozesse, nutzt kein JCEF, keine nativen Bibliotheken und keine
Registry. Folgende Funktionen können aber **über die IDE** indirekt Prozesse auslösen – je nach
Projektkonfiguration:

| Funktion | Möglicher Prozess |
|---|---|
| `get_problems` | externe Annotatoren der IDE (z. B. PHP_CodeSniffer, PHPStan, PHP CS Fixer), falls im Projekt aktiviert |
| `reformat_code` | externe Formatter, falls als Code-Style-Werkzeug konfiguriert |
| Speichern geänderter Dateien | vorhandene File Watcher des Projekts |
| VCS-Tools, Commit-Nachricht | `git.exe` über das Git-Plugin der IDE |
| Klick auf externen Link | Standardbrowser (nach Bestätigung) |

Wer das ausschließen muss, deaktiviert die betreffenden Inspektionen/File Watcher im Projekt.

### Gespeicherte Daten

- Chatverläufe liegen im Klartext unter `<IDE-System-Verzeichnis>/oo-assistant/<Projekt-Hash>/chats`
  (unter Windows typischerweise `%LOCALAPPDATA%\JetBrains\<Produkt>\oo-assistant\…`) und werden nach
  der eingestellten Aufbewahrungsdauer (Standard 90 Tage) gelöscht.
- Der API-Key liegt im IDE-PasswordSafe (Windows: Credential Manager bzw. KeePass, je nach IDE-Einstellung).

## Entwicklung

| Paket | Inhalt |
|---|---|
| `settings` | Einstellungen, Credentials (PasswordSafe), Settings-Seiten |
| `sandbox` | `PathPolicy`, Deny-/Write-Deny-Regeln |
| `llm` | LiteLLM-Client (SSE-Streaming, Tool Calls, Modellkatalog) |
| `agent` | Agent-Loop, Prompt-Aufbau/Caching, Kompaktierung, Regeln |
| `tools` | Tool-Schnittstelle, Registry, lesende/schreibende Tools |
| `changes` | Checkpoints, Review, Hunk-Accept/Reject |
| `chat` | Konversation, Verlauf, Kontext/Anhänge |
| `ui` | Tool Window, Chat, Review, Actions |
| `php`, `vcs` | optionale Tools (nur wenn PHP- bzw. VCS-Plugin vorhanden) |

Einheitliche Maße, Schriften und Farben der Chat-Oberfläche liegen zentral in `ui/ChatTheme.kt`.
Visuelle Kontrolle ohne IDE-Start (rendert PNGs nach `build/ui-preview/`, helles und dunkles Theme):

```bash
OO_UI_PREVIEW=1 ./gradlew test --tests "*ChatPreviewTest*" -PplatformLocalPath="..."
```

Weitere Tools können andere Plugins über den Extension Point `oo.assistant.toolProvider` beisteuern.
