package oo.assistant.chat

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import oo.assistant.agent.Prompts
import oo.assistant.agent.RuleInjection
import oo.assistant.agent.RulesLoader
import oo.assistant.agent.ScopedRule
import oo.assistant.changes.ChangeTracker
import oo.assistant.tools.ReadCache
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolRegistry
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.sandbox.ToolInputException
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.ToolSupport
import kotlin.math.min

/** Editor-Zustand beim Senden (vom EDT gesammelt). */
data class EditorContext(
    val file: String?,
    val caretLine: Int?,
    val selectionStart: Int? = null,
    val selectionEnd: Int? = null,
)

/**
 * Baut die User-Nachricht inkl. <context>-Block. Der Inhalt wird beim Senden eingefroren und
 * später nie verändert (Cache-Präfix). Spätere Dateiänderungen werden als Hinweis in der
 * nächsten Nachricht vermerkt.
 */
object ContextComposer {

    data class Composed(val content: String, val attachments: List<AttachmentRef>, val warnings: List<String>)

    suspend fun compose(
        project: Project,
        mode: ChatMode,
        userText: String,
        attachments: List<AttachmentRef>,
        editor: EditorContext?,
        previousAttachments: List<AttachmentRef>,
        /** Eingeschränkte Projektregeln (Dateimuster/manuell) – `null` = keine. */
        rules: List<ScopedRule> = emptyList(),
        /** Bereits im gesendeten Verlauf enthaltene Regeln (werden nicht erneut angehängt). */
        injectedRules: Set<String> = emptySet(),
    ): Composed {
        val sandbox = ProjectSandbox.get(project)
        val settings = AssistantSettings.get()
        val warnings = mutableListOf<String>()
        val frozen = mutableListOf<AttachmentRef>()
        /** Pfade im Kontext dieser Nachricht – für Regeln mit Dateimuster. */
        val contextPaths = LinkedHashSet<String>()
        /** Ausdrücklich angeforderte Regeln (#rule:name). */
        val requestedRules = mutableListOf<ScopedRule>()
        val sb = StringBuilder("<context>\nmode: ").append(Prompts.modeInstruction(mode)).append('\n')

        if (editor?.file != null) {
            try {
                val file = sandbox.findForRead(editor.file)
                val rel = sandbox.relativePath(file)
                contextPaths += rel
                sb.append("active_editor: ").append(rel)
                editor.caretLine?.let { sb.append(" (caret line ").append(it).append(')') }
                sb.append('\n')
                if (editor.selectionStart != null && editor.selectionEnd != null) {
                    val from = editor.selectionStart
                    val to = min(editor.selectionEnd, from + settings.maxReadWindowLines - 1)
                    val text = readAction {
                        val doc = ToolSupport.document(file)
                        ToolSupport.numbered(doc, from, to)
                    }
                    // Gekürzte Auswahl ehrlich beschriften, damit das Modell den Rest gezielt nachliest
                    val label = if (to < editor.selectionEnd) {
                        "selection ($rel lines $from-$to of selected $from-${editor.selectionEnd}, truncated – read the rest with read_file)"
                    } else {
                        "selection ($rel lines $from-${editor.selectionEnd})"
                    }
                    sb.append(label).append(":\n").append(text)
                }
            } catch (_: AccessDeniedException) {
                // Gesperrte Datei im Editor: nicht erwähnen
            } catch (_: ToolInputException) {
            }
        }

        if (attachments.isNotEmpty()) {
            sb.append("attachments:\n")
            for (ref in attachments) {
                val special = ref.special
                if (special != null) {
                    when (special.kind) {
                        SpecialKind.LOCAL_CHANGES -> {
                            sb.append(renderLocalChanges(project))
                            frozen += ref.copy(contentHash = null)
                        }
                        SpecialKind.RULE -> {
                            val rule = rules.firstOrNull { it.name.equals(special.name, ignoreCase = true) }
                            if (rule == null) {
                                warnings += "Regel '${special.name}' nicht gefunden (Ordner ${RulesLoader.RULES_DIR})."
                            } else {
                                requestedRules += rule
                                frozen += ref.copy(contentHash = null)
                            }
                        }
                    }
                    continue
                }
                val image = ref.image
                if (image != null) {
                    // Das Bild selbst geht als eigener Inhaltsteil mit dieser Nachricht (PromptBuilder)
                    sb.append("--- image attached by the user: ").append(image.label.replace(Regex("[\\r\\n]+"), " ").take(120))
                        .append(" (included with this message) ---\n")
                    frozen += ref.copy(contentHash = null)
                    continue
                }
                val snippet = ref.chat
                if (snippet != null) {
                    sb.append(renderChatSnippet(ref, snippet))
                    frozen += ref.copy(contentHash = null)
                    continue
                }
                try {
                    val file = sandbox.findForRead(ref.path)
                    val rel = sandbox.relativePath(file)
                    contextPaths += rel
                    if (file.isDirectory) {
                        // Projekt-Root ("Projektstruktur"): zwei Ebenen, sonst nur der Ordnerinhalt
                        val depth = if (rel.isEmpty()) 2 else 1
                        val listing = readAction {
                            val lines = mutableListOf<String>()
                            fun walk(dir: com.intellij.openapi.vfs.VirtualFile, level: Int) {
                                for (child in dir.children.filter { sandbox.isReadAllowed(it) }.sortedBy { it.name.lowercase() }) {
                                    if (lines.size >= 300) return
                                    lines += "  ".repeat(level) + child.name + if (child.isDirectory) "/" else ""
                                    if (child.isDirectory && level < depth) walk(child, level + 1)
                                }
                            }
                            walk(file, 1)
                            lines.joinToString("\n")
                        }
                        sb.append(if (rel.isEmpty()) "--- project structure (2 levels) ---\n" else "--- folder $rel/ (contents via tools) ---\n").append(listing).append('\n')
                        frozen += ref.copy(path = rel, isDirectory = true)
                        continue
                    }
                    val rendered = smartReadAction(project) {
                        val doc = ToolSupport.document(file)
                        val total = ToolSupport.lineCount(doc)
                        val hash = doc.text.hashCode()
                        val body = when {
                            ref.startLine != null -> {
                                val from = ref.startLine.coerceIn(1, total.coerceAtLeast(1))
                                val to = min((ref.endLine ?: from).coerceAtLeast(from), from + settings.maxReadWindowLines * 2 - 1).coerceAtMost(total)
                                val kind = if (ref.selection) ", selected by the user" else ""
                                "--- $rel lines $from-$to (of $total$kind) ---\n" + ToolSupport.numbered(doc, from, to)
                            }
                            total <= settings.largeFileLineThreshold ->
                                "--- $rel ($total lines) ---\n" + ToolSupport.numbered(doc, 1, total)
                            else -> {
                                val outline = ToolSupport.outline(project, file, doc)
                                "--- $rel ($total lines, large file: outline only – read parts with read_symbol/read_file) ---\n" +
                                    (if (outline.isNotEmpty()) ToolSupport.renderOutline(outline) else ToolSupport.numbered(doc, 1, settings.readWindowLines))
                            }
                        }
                        body to hash
                    }
                    sb.append(rendered.first)
                    if (!rendered.first.endsWith("\n")) sb.append('\n')
                    frozen += ref.copy(path = rel, contentHash = rendered.second)
                } catch (e: AccessDeniedException) {
                    warnings += "${ref.path}: ${e.message}"
                } catch (e: ToolInputException) {
                    warnings += "${ref.path}: ${e.message}"
                }
            }
        }

        // Hinweise auf seit dem Anhängen geänderte Dateien
        val attachedNow = frozen.map { it.path }.toSet()
        val latestPrevious = previousAttachments.filter { !it.isDirectory && it.contentHash != null }.associateBy { it.path }
        val changed = mutableListOf<String>()
        for ((path, ref) in latestPrevious) {
            if (path in attachedNow) continue
            val currentHash = try {
                val file = sandbox.findForRead(path)
                readAction { ToolSupport.text(file).hashCode() }
            } catch (_: Exception) {
                null
            }
            if (currentHash != null && currentHash != ref.contentHash) {
                changed += path
                frozen += ref.copy(contentHash = currentHash, hidden = true)
            }
        }
        if (changed.isNotEmpty()) {
            sb.append("notes: These previously attached files changed since they were attached (re-read if relevant): ")
                .append(changed.sorted().joinToString(", ")).append('\n')
        }
        // Projektregeln: ausdrücklich angeforderte und solche, deren Dateimuster auf den Kontext passen
        val alreadySent = injectedRules.map { it.lowercase() }.toSet()
        val applicable = (requestedRules + RuleInjection.matching(rules, contextPaths, alreadySent))
            .distinctBy { it.name.lowercase() }
            .filter { it.name.lowercase() !in alreadySent || it in requestedRules }
        if (applicable.isNotEmpty()) {
            sb.append("project_rules (additional project rules for this request - follow them):\n")
                .append(RuleInjection.renderAll(applicable))
        }
        sb.append("</context>\n\n").append(userText.trim())
        return Composed(sb.toString(), frozen, warnings)
    }

    /** Uncommitted Diff über das VCS-Tool (nur, wenn das VCS-Modul der IDE aktiv ist). */
    private suspend fun renderLocalChanges(project: Project): String {
        val tool = ToolRegistry.tools(project).firstOrNull { it.name == "vcs_diff" }
            ?: return "--- local changes: not available (no VCS support in this IDE) ---\n"
        val ctx = ToolContext(
            project = project, sandbox = ProjectSandbox.get(project), changes = ChangeTracker.get(project), runId = 0,
            conversationId = "", settings = AssistantSettings.get(), readCache = ReadCache(), callNumber = 0,
            confirm = { false },
        )
        val result = try {
            tool.execute(ctx, JsonObject(emptyMap()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return "--- local changes: could not be read (${e.message ?: e.javaClass.simpleName}) ---\n"
        }
        return "--- local changes (uncommitted diff of the working copy) ---\n" + result.text.trimEnd() + "\n--- end of local changes ---\n"
    }

    /** Text ohne Datei (Chat-Markierung, Konsole, Codeblock): wörtlich (gekürzt), mit Herkunft – ohne Hash. */
    internal fun renderChatSnippet(ref: AttachmentRef, snippet: ChatSnippet): String {
        val text = snippet.text.trimEnd()
        val limit = if (snippet.origin == SnippetOrigin.DIFF) MAX_DIFF_CHARS else MAX_CHAT_SNIPPET_CHARS
        val cut = text.length > limit
        // Konsolen: das Ende ist meist relevanter (Exception, Exit-Code) als der Anfang
        val body = when {
            !cut -> text
            snippet.origin == SnippetOrigin.CONSOLE -> text.takeLast(limit)
            else -> text.take(limit)
        }
        val lines = ref.lineRange?.let { " lines $it" } ?: ""
        val title = snippet.title.replace(Regex("[\\r\\n]+"), " ").take(120)
        val (head, end) = when (snippet.origin) {
            SnippetOrigin.CHAT -> "selected by the user in this chat (\"$title\"$lines" to "end of chat selection"
            SnippetOrigin.CONSOLE -> "console output of \"$title\" (selected by the user$lines" to "end of console output"
            SnippetOrigin.CODE_BLOCK -> "code block from an earlier answer, chosen by the user (language: $title" to "end of code block"
            SnippetOrigin.DIFF -> "version control changes: $title (attached by the user" to "end of changes"
        }
        return buildString {
            append("--- ").append(head)
            if (cut) append(if (snippet.origin == SnippetOrigin.CONSOLE) ", truncated: last part only" else ", truncated")
            append(") ---\n").append(body).append('\n')
            append("--- ").append(end).append(" ---\n")
        }
    }

    private const val MAX_CHAT_SNIPPET_CHARS = 20_000
    /** Diffs sammelt [oo.assistant.vcs.DiffCollector] bereits gekürzt (≈ 60.000 Zeichen plus Dateiliste). */
    private const val MAX_DIFF_CHARS = 80_000
}
