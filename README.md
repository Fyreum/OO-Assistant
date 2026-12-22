# OO Assistant

Interner KI-Coding-Assistent für PhpStorm (ab 2026.3, Build 263) als Ersatz für den JetBrains AI Assistant.
Alle Modellanfragen gehen ausschließlich an den firmeninternen LiteLLM-Proxy; alle Agentenfunktionen
laufen über IDE-APIs (kein Terminal, keine PowerShell, keine externen Prozesse).

Der vollständige Entwurf steht in [PLAN.md](PLAN.md).

## Funktionen

- **Chat** mit Streaming, Markdown und Codeblöcken (Syntax-Highlighting, Kopieren, an Cursor einfügen).
- **Codeblöcke übernehmen:** Button „In Datei übernehmen…“ am Codeblock – in die erkannte Datei (Pfad aus der
  Info-Zeile bzw. aus `` `pfad/Datei.php` `` direkt davor), in die aktive Datei, eine gewählte Datei oder die vom Agenten
  bestimmte. Der Agent arbeitet den Block im Code-Modus ein, das Ergebnis landet wie immer im Review.
  „Als neue Datei anlegen…“ legt die Datei ohne Modell direkt an (gleiche Sperren wie für den Agenten).
- **Modi:** *Ask* (Fragen + lesende Tools), *Plan* (Umsetzungsplan + lesende Tools, Button „Plan umsetzen“),
  *Code* (Implementierung + schreibende Tools), *Analyse* (gründliche Prüfung mit Sub-Agenten, nur lesend, siehe unten).
- **Analyse-Modus** für gründliche Prüfungen eines Ablaufs, Features oder Moduls (z. B. des Checkouts): Architektur,
  Schwachstellen, Lücken. Der Agent geht in festen Schritten vor:
  1. Umfang klären (`ask_user`, falls Ziel oder Schwerpunkt unklar sind).
  2. Einstiegspunkte und Ablauf selbst erfassen.
  3. Teilbereiche mit `run_subagents` an **Sub-Agenten** verteilen.
  4. Schwere Befunde von eigenen Sub-Agenten **gegenprüfen** lassen (sie versuchen, den Befund zu widerlegen).
  5. Am Ende ein **Bericht** mit Zusammenfassung, Architektur, Befunden nach Schwere (Ort, Szenario, Beleg,
     Empfehlung, bestätigt/unbestätigt), Lücken und nächsten Schritten.

  Jeder Sub-Agent hat einen eigenen, frischen Kontext und nur lesende Tools, also keine Rückfragen und keine weiteren
  Sub-Agenten. So kann die Analyse viel mehr Code lesen, als in einen Chat passt. Sub-Agenten laufen parallel; ihr
  Fortschritt erscheint live in einer eigenen Karte im Chat. Hat ein Sub-Agent sein Schrittbudget aufgebraucht, muss er
  ohne weitere Tools seinen Bericht liefern. System-Prompt, Projektkontext und Tool-Definitionen sind dieselben wie
  beim Haupt-Agenten, daher greift der Prompt-Cache. Ihre Tokens zählen zum Chat.
  Unter dem Bericht speichert **„Bericht speichern…“** ihn als Markdown-Datei und öffnet sie.
  Start: Modus *Analyse* wählen, `/audit <Bereich>` (allgemeine Checkliste) oder ein eigenes **Analyse-Profil**, also
  ein Projekt-Prompt mit `mode: analyze`, z. B. `.oo-assistant/prompts/checkout-audit.md`:

  ```markdown
  ---
  description: Checkout gründlich prüfen
  mode: analyze
  ---
  Analysiere den Checkout-Prozess (Warenkorb → Adresse → Versand → Zahlung → Bestellung → Bestätigung).
  Prüfe insbesondere: Preise, Rabatte, Versandkosten und Steuern werden auf dem Server berechnet; Gutscheine
  (Kombinierbarkeit, Mehrfacheinlösung); Lagerbestand und Race Conditions; doppeltes Absenden; Payment-Callbacks
  und Webhooks (Signaturprüfung, Idempotenz, Betragsabgleich); erlaubte Statusübergänge der Bestellung;
  Rollback bei Zahlungsfehlern; Zugriff auf fremde Bestellungen (IDOR); CSRF; personenbezogene Daten in Logs/Mails;
  Timeouts und Fehlerantworten der Zahlungsanbieter.
  $ARGUMENTS
  ```

  Grenzen: Die Analyse ist statisch. Konfiguration aus Datenbank oder `.env` (gesperrt) und das Laufzeitverhalten
  sieht der Agent nicht; der Bericht nennt das unter „Lücken & nicht geprüft“. Ein Pentest wird nicht ersetzt.
- **Reasoning-Aufwand:** Auswahl neben dem Modell (Vorgabe „Standard“ = nichts senden, Vorgabe des Modells).
  Angeboten werden nur Stufen, die das Modell unterstützt – aus der LiteLLM-Modellinfo (`supports_reasoning`,
  `supports_<stufe>_reasoning_effort`) bzw. bekannten Modellfamilien (GPT-5.x, o-Serie, Claude ≥ 3.7, Gemini ≥ 2.5).
  Gesendet wird `reasoning_effort`; bei Claude werden Thinking-Blöcke in Tool-Schleifen korrekt zurückgegeben.
- **Thinking:** Den Gedankengang des Modells (`reasoning_content` bzw. Claude-Thinking-Blöcke) zeigt der Chat als
  einklappbaren Abschnitt „Thinking“ über der Antwort – während das Modell nachdenkt mit Shimmer-Animation, danach mit
  Dauer. Claude ab Opus 4.7 bzw. Generation 5 sendet den Text nur auf Anfrage: dafür wird `thinking.display =
  "summarized"` mitgeschickt (Einstellung „Anthropic: Gedankengang (Thinking) anfordern“, Standard an). Opus 4.7/4.8
  denken nur mit gewählter Reasoning-Stufe nach; bei „Standard“ bleibt die Anfrage dort unverändert. Bei Antworten,
  die nur aus Tool-Aufrufen bestehen, steht der Gedankengang als Zeile in der Tool-Karte. Er wird nur angezeigt, nie
  erneut an das Modell gesendet.
- **Modellkosten:** In der Modellauswahl steht rechts bei jedem Modell ein Geld-Icon – grün, orange oder rot je nach
  Preis pro 1 Mio. Ausgabe-Tokens laut LiteLLM (`output_cost_per_token`; ohne Preisangabe nach Modellfamilie, grau =
  unbekannt). Schwellwerte unter *Einstellungen › Modellkosten* (Standard: orange ab 8 $, rot ab 18 $ – Haiku grün,
  Sonnet orange, Opus rot). Der Tooltip zeigt die Preise.
- **Anhänge:** Dateien/Ordner/Auswahl per `@`, Drag & Drop, Kontextmenü „Zum Chat hinzufügen“
  (`Strg+Alt+Shift+A`). Geänderte Anhänge werden beim nächsten Senden automatisch neu eingelesen.
  Im Plus-Menü zusätzlich „Lokale Änderungen“ (nicht committeter Diff) und optionale Projektregeln; im Text
  wirken `#localChanges` und `#rule:name` genauso.
- **Bilder** (z. B. Screenshots einer Fehlermeldung oder eines UI-Entwurfs): `Strg+V` im Eingabefeld, Drag & Drop
  einer Bilddatei oder Plus-Menü („Bild aus Zwischenablage“, „Bilddatei“). Bilder werden auf max. 1568 px bzw.
  ≈ 1,15 Megapixel verkleinert und als `image_url` an LiteLLM gesendet – nur an Modelle, die laut LiteLLM-Modellinfo
  Bilder verarbeiten (`supports_vision`; unbekannt = senden). Gespeichert werden sie wie der Verlauf lokal im
  IDE-Systemverzeichnis; Bilder ohne zugehörigen Chat werden beim nächsten Start gelöscht.
- **Slash-Befehle** (`/` im leeren Eingabefeld öffnet die Liste): `/explain`, `/tests`, `/docs`, `/refactor`,
  `/review`, `/fix`, `/analyze`, `/review-changes`, `/explain-commit`, `/pr-description`, `/audit`, `/compact`. Text hinter dem Befehl geht als Zusatzhinweis mit; Befehle wechseln bei
  Bedarf in ihren Modus (z. B. `/tests` → Code). **Eigene Prompts** als Markdown-Dateien:
  `.oo-assistant/prompts/<name>.md` (Projekt, teilbar) bzw. `<IDE-Konfiguration>/oo-assistant/prompts/<name>.md`
  (nur für mich). Optionales Frontmatter `description:` und `mode: ask|plan|code|analyze`; `$ARGUMENTS` steht für den
  Text hinter dem Befehl. Gleichnamige Prompts überschreiben eingebaute (Projekt vor Nutzer). In der Befehlsliste legt
  „Neuer Projekt-Prompt…“ eine Vorlage an.
- **Inline-Bearbeitung** (`Strg+\`, Kontextmenü *OO Assistant › Inline bearbeiten…*): Anweisung in einem kleinen
  Popup am Cursor eingeben. Mit Markierung schreibt das Modell die markierten Zeilen um, ohne Markierung fügt es Code
  an der Cursorzeile ein. Der Vorschlag steht sofort farbig markiert im Editor und im Review; die Leiste über dem Editor
  bietet *Annehmen*, *Verwerfen*, *Diff* und *Nachbessern…* (weitere Anweisung auf den Vorschlag). Eine Anfrage ohne
  Tools mit der Datei (bzw. einem Ausschnitt bei großen Dateien) und den passenden Projektregeln; Modell = Modell des
  aktuellen Chats.
- **Editor-Aktionen** (Kontextmenü *OO Assistant*): *Code erklären*, *Probleme finden*, *Refactoring vorschlagen*,
  *Dokumentation erzeugen*, *Tests erzeugen* – jeweils für die Markierung oder, ohne Markierung, für die Methode/Klasse
  am Cursor. Doku und Tests laufen im Code-Modus mit Review, die übrigen nur lesend.
- **„Mit OO Assistant beheben“** per `Alt+Enter` auf Fehlern und Warnungen: Meldungen der Zeile (bzw. Markierung)
  und der umgebende Code gehen an den Agenten (Code-Modus, Review).
- **Konsolen** (Run, Debug, Tests – Kontextmenü *OO Assistant*): *Ausgabe analysieren* (Ursache, betroffene Stellen,
  Lösungsvorschlag) bzw. *Zum Chat hinzufügen*. Gesendet wird die Markierung, sonst das Ende der Ausgabe.
- **Tools** (in-process, nur innerhalb des Projektordners): Datei-Outline/Fenster/Symbol lesen, Suche im Index
  (Text, Symbole, Usages, Implementierungen, Definitionen), IDE-Probleme, Such-/Ersetz-Edits, Symbol ersetzen,
  Refactoring-Rename, Formatieren, Anlegen/Verschieben/Löschen (mit Bestätigung), PHP-Klasseninfo und
  Typhierarchie, VCS-Status/Diff.
- **MCP-Server über HTTP** (z. B. interne Jira-/Confluence-Server, Transport „Streamable HTTP“): unter
  *Settings → Tools → OO Assistant → MCP-Server* mit Name, URL und optionalem Auth-Header (z. B.
  `Authorization: Bearer <Token>`, Wert im Passwortspeicher). Die Tools erscheinen für den Agenten als
  `mcp__<name>__<tool>`. Vom Server als lesend gekennzeichnete Tools (`readOnlyHint`) gibt es in allen Modi, alle
  anderen nur im Code-Modus und standardmäßig erst nach Bestätigung; pro Server einstellbar, einzelne Tools lassen sich
  ausblenden. Die Tool-Listen werden beim IDE-Start bzw. nach „Übernehmen“ geladen und bleiben danach stabil
  (Prompt-Cache). Nicht unterstützt: stdio-Server (Prozesse), OAuth-Anmeldung, Ressourcen/Prompts des Servers.
- **Rückfragen** (`ask_user`, in allen Modi): Das Modell kann 1–4 Fragen mit Antwortoptionen stellen. Die Fragen
  erscheinen über dem Eingabefeld (Optionen per Klick oder Taste 1–n, Mehrfachauswahl, eigene Antwort im Textfeld,
  „Überspringen“); der Lauf wartet so lange. Fragen und Antworten bleiben im Verlauf sichtbar.
- **Große Dateien:** Outline zuerst, gezieltes Nachladen per Zeilenfenster oder Symbol, Edits per Such/Ersetz
  statt Komplett-Überschreiben.
- **Review:** Nach jedem Agentenlauf alle Änderungen im Tab „Änderungen“ als Diff – pro Datei, pro Hunk oder
  komplett übernehmen/verwerfen. Zusätzlich Local-History-Label vor jedem Lauf.
- **Commit-Message** aus dem Diff der ausgewählten Änderungen mit dem kleinen Modell (Button im Commit-Dialog).
- **Änderungen vor dem Commit prüfen:** Button *Änderungen prüfen* in der Toolbar der Commit-Message bzw. im
  Kontextmenü der Änderungsliste – die ausgewählten Änderungen gehen als Diff in den Chat (Ask-Modus), Befunde mit
  klickbarem `pfad:zeile`. Optional als Commit-Prüfung: Checkbox *Mit OO Assistant prüfen* in den Commit-Optionen
  (Standard aus, eine Anfrage pro Commit). Findet das Modell etwas, bietet das Commit-Fenster *Im Chat anzeigen*
  (neuer Chat zum Nachfragen) oder *Trotzdem committen*; Fehler blockieren den Commit nie.
- **Commits erklären und PR-Beschreibungen:** im VCS-Log (Kontextmenü *OO Assistant*) für markierte Commits
  *Commits erklären* bzw. *PR-Beschreibung aus Auswahl erzeugen* (bis 30 Commits). Im Git-Menü erzeugt
  *PR-Beschreibung erzeugen* die Beschreibung für den aktuellen Branch gegenüber einem wählbaren Basis-Branch
  (Diff ab dem Merge-Base wie im Pull Request, plus Commit-Messages). Ausgabe als kopierbarer Markdown-Block.
- **Projektregeln** aus Markdown (`.oo-assistant/rules.md`, optional `AGENTS.md`) sowie einzelne Regeln als
  Markdown-Dateien in `.oo-assistant/rules/`. Per Frontmatter einschränkbar:

  ```markdown
  ---
  applies_to: "src/Legacy/, *.twig"   # gitignore-Syntax; ohne Angabe gilt die Regel immer
  apply: manual                       # optional: nur auf Anforderung (#rule:name bzw. Plus-Menü)
  description: Regeln für Legacy-Code
  ---
  Keine neuen Abhängigkeiten in Legacy-Klassen …
  ```

  Regeln mit `applies_to` werden einmal pro Chat angehängt, sobald eine passende Datei im Kontext ist (Anhang,
  aktive Datei) oder der Agent sie per Tool liest bzw. ändert – als Zusatz an der Nachricht bzw. am Tool-Ergebnis,
  damit der Prompt-Cache erhalten bleibt.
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

1. *Settings → Tools → OO Assistant*: LiteLLM-URL und API-Key eintragen, „Verbindung testen“.
   URL und Key werden im Passwortspeicher der IDE (PasswordSafe) abgelegt, nicht in Konfigurationsdateien.
2. Kleines Modell (Titel, Kompaktierung, Commit-Messages) auswählen. Das Chat-Modell wird direkt in der
   Eingabeleiste des Chats gewählt (mit Suchfilter); die letzte Wahl gilt als Vorgabe für neue Chats.
   Daneben wird der Reasoning-Aufwand gewählt (Standard: „Standard“); er gilt pro Chat.
3. Optional Schriftgrößen (Chat/Code, Abschnitt „Darstellung“), Cache-Modus, Token-Limits, Deny-Listen und
   Commit-Konventionen anpassen. Schriftgrößen wirken sofort auf offene Chat-Fenster.
4. *Settings → Tools → OO Assistant → Projekt*: Pfad der Regeldatei, projektspezifische Deny-Listen.
5. Optional Analyse-Modus anpassen (Abschnitt „Analyse-Modus (Sub-Agenten)“): Modell der Sub-Agenten (leer =
   Chat-Modell), Schritte je Sub-Agent (Standard 30), gleichzeitige Sub-Agenten (Standard 3; bei Rate-Limits senken).
6. Optional MCP-Server eintragen (Abschnitt „MCP-Server“, „Verbindung testen“ im Dialog listet die Tools).
7. Tool Window **OO Assistant** (rechts) öffnen. Regeldatei über *Tools → OO Assistant: Projektregeln öffnen*
   anlegen.

Netzwerk: LiteLLM- und MCP-Anfragen nutzen die Proxy- und Zertifikatseinstellungen der IDE
(*Settings → Appearance & Behavior → System Settings → HTTP Proxy* bzw. *Tools → Server Certificates*).
Selbst signierte Zertifikate interner Server dort hinterlegen (oder beim ersten Zugriff im Dialog der IDE
akzeptieren). Das Zertifikat muss den Hostnamen der URL enthalten (Subject Alternative Name) – die Prüfung des
Hostnamens lässt sich nicht abschalten. Weiterleitungen werden nicht verfolgt (Zugangsdaten bleiben beim Ziel).

## Sicherheit

- Zugriffe nur innerhalb des Projektordners; Pfade werden normalisiert und gegen Symlinks/Junctions, 8.3-Kurznamen,
  UNC-Pfade, Alternate Data Streams und reservierte Gerätenamen geprüft.
- **Deny-Liste** (gitignore-Syntax, global + pro Projekt), z. B. `.env`, `*.pem`, `*.key`, `secrets/`.
  Gesperrte Dateien sind für das Modell weder lesbar noch in Suchergebnissen sichtbar; im Commit-Diff
  erscheint nur der Dateiname.
- **`.aiignore`** im Projekt-Root (gitignore-Syntax, kompatibel zum JetBrains AI Assistant) wirkt als zusätzliche
  Deny-Ebene. Sie kann nur sperren, nicht freigeben; Änderungen greifen sofort (auch ungespeichert im Editor).
- **Schreibsperre** (z. B. `vendor/`, `node_modules/`). Fest eingebaut und nicht aufhebbar:
  `.git/`, `.idea/`, `.run/`, `*.run.xml`, `.oo-assistant/` (Regeln, Prompts), `/.aiignore` sowie die konfigurierte Regeldatei –
  damit kann der Agent weder File Watcher, Startup-Tasks oder Run-Konfigurationen anlegen
  (die IDE würde sonst Prozesse starten) noch sich dauerhafte Anweisungen in die Regeln schreiben.
- Deny-/Schreibsperr-Ebenen (fest eingebaut, global, Projekt, `.aiignore`) werden getrennt ausgewertet:
  `!muster` hebt nur Muster derselben Ebene auf – ein Repository kann globale Sperren nicht aushebeln.
- Regeldatei und `AGENTS.md` werden durch die Sandbox gelesen; `AGENTS.md` ist standardmäßig aus
  (nur für vertrauenswürdige Repositories aktivieren).
- Modellantworten werden ohne Roh-HTML und ohne Bilder gerendert (kein Nachladen externer
  Ressourcen); externe Links öffnen erst nach Bestätigung.
- Schreibende Tools nur im Code-Modus; destruktive Aktionen mit Bestätigungsdialog. Sub-Agenten (Analyse-Modus) sind
  immer nur lesend, können nicht nachfragen und keine weiteren Sub-Agenten starten; die Sperre greift bei der Ausführung.
- MCP-Server: nur vom Nutzer eingetragene HTTP(S)-Endpunkte (keine Projektdatei kann Server hinzufügen),
  Ergebnisse gelten für das Modell als Daten, nicht als Anweisungen; schreibende MCP-Tools nur im Code-Modus und
  standardmäßig mit Bestätigung; der Dialog zeigt alle Argumente ungekürzt.

### Minimal-invasiver Betrieb

Das Plugin selbst startet keine Prozesse, nutzt kein JCEF, keine nativen Bibliotheken und keine
Registry. Folgende Funktionen können aber **über die IDE** indirekt Prozesse auslösen – je nach
Projektkonfiguration:

| Funktion | Möglicher Prozess |
|---|---|
| `get_problems` | externe Annotatoren der IDE (z. B. PHP_CodeSniffer, PHPStan, PHP CS Fixer), falls im Projekt aktiviert |
| `reformat_code` | externe Formatter, falls als Code-Style-Werkzeug konfiguriert |
| Speichern geänderter Dateien | vorhandene File Watcher des Projekts |
| VCS-Tools, Commit-Nachricht/-Prüfung, Commits erklären, PR-Beschreibung | `git.exe` über das Git-Plugin der IDE |
| Klick auf externen Link | Standardbrowser (nach Bestätigung) |

Wer das ausschließen muss, deaktiviert die betreffenden Inspektionen/File Watcher im Projekt.

### Gespeicherte Daten

- Chatverläufe liegen im Klartext unter `<IDE-System-Verzeichnis>/oo-assistant/<Projekt-Hash>/chats`
  (unter Windows typischerweise `%LOCALAPPDATA%\JetBrains\<Produkt>\oo-assistant\…`) und werden nach
  der eingestellten Aufbewahrungsdauer (Standard 90 Tage) gelöscht. Angehängte Bilder liegen daneben unter
  `…/oo-assistant/<Projekt-Hash>/images` und werden mit ihrem letzten Chat gelöscht.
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

Große Chats bleiben flüssig, weil nur aufgebaut wird, was man sieht: Beim Öffnen nur die letzten Runden (ältere beim
Hochscrollen, `ui/ChatWindowing.kt`), Verläufe von Sub-Agenten und Zeilen von Tool-Gruppen erst beim Aufklappen. Alle
HTML-Ansichten teilen ein Stylesheet. Messwerte für einen großen Analyse-Chat (Präfix `PERF`):

```bash
OO_PERF=1 OO_UI_PREVIEW=1 ./gradlew test --tests "*ChatPerfTest*" --rerun -i
```

Weitere Tools können andere Plugins über den Extension Point `oo.assistant.toolProvider` beisteuern.
