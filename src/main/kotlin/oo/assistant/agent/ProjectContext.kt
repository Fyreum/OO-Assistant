package oo.assistant.agent

import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import oo.assistant.llm.StreamAccumulator
import oo.assistant.sandbox.AccessDeniedException
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.settings.ProjectAssistantSettings
import oo.assistant.tools.ToolSupport
import java.nio.file.Files
import java.nio.file.Path

/** Wann eine Regel aus `.oo-assistant/rules/` gilt. */
enum class RuleApply {
    /** Immer – wird wie die Regeldatei beim Chat-Start eingefroren. */
    ALWAYS,
    /** Nur wenn eine passende Datei im Kontext ist (Anhang, aktive Datei, Tool-Zugriff des Agenten). */
    FILES,
    /** Nur auf Anforderung (`#rule:name` bzw. Kontextmenü „Regel“). */
    MANUAL,
}

/** Einzelne Regel aus `.oo-assistant/rules/<name>.md` (mit optionalem Frontmatter). */
data class ScopedRule(
    val name: String,
    val source: String,
    val apply: RuleApply,
    val patterns: List<String>,
    val description: String?,
    val text: String,
) {
    private val matcher by lazy { oo.assistant.sandbox.GlobRules(patterns) }

    /** Passt die Regel auf [relativePath] (nur [RuleApply.FILES])? */
    fun matches(relativePath: String): Boolean =
        apply == RuleApply.FILES && relativePath.isNotBlank() && matcher.matches(relativePath)
}

/**
 * Projektregeln aus Markdown: Regeldatei (Standard: .oo-assistant/rules.md), optional AGENTS.md und
 * einzelne Regeln als Markdown-Dateien im Ordner `.oo-assistant/rules/`. Letztere können per Frontmatter eingeschränkt werden:
 *
 * ```
 * ---
 * applies_to: "src/Legacy/, *.twig"   # nur für passende Dateien (gitignore-Syntax)
 * apply: manual                         # oder: nur auf Anforderung (#rule:name)
 * description: Regeln für Legacy-Code
 * ---
 * ```
 */
object RulesLoader {
    const val MAX_CHARS = 30_000

    /** Größere Dateien werden nicht als Regeln eingelesen. */
    const val MAX_FILE_BYTES = 256 * 1024

    /** Ordner für einzelne (ggf. eingeschränkte) Regeln. Liegt unter dem fest schreibgeschützten `.oo-assistant/`. */
    const val RULES_DIR = ".oo-assistant/rules"

    /** Höchstzahl eingelesener Dateien im Regelordner. */
    const val MAX_RULE_FILES = 50

    data class Rules(
        val text: String,
        val sources: List<String>,
        val truncated: Boolean,
        /** Übersprungene Kandidaten (gesperrt, außerhalb des Projekts, zu groß, kein Text …). */
        val warnings: List<String> = emptyList(),
        /** Eingeschränkte Regeln ([RuleApply.FILES], [RuleApply.MANUAL]) – nicht Teil von [text]. */
        val scoped: List<ScopedRule> = emptyList(),
    ) {
        /** Nur der eingefrorene Teil zählt: eingeschränkte Regeln werden bei Bedarf angehängt. */
        val hash: Int get() = text.hashCode()

        fun rule(name: String): ScopedRule? = scoped.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    /**
     * Liest die Regeldateien. Der Pfad stammt aus der teilbaren .idea/oo-assistant.xml und ist daher
     * nicht vertrauenswürdig: Jeder Kandidat läuft durch die Sandbox (nur innerhalb des Projekts,
     * Deny-List, Symlinks). Wirft nie – Probleme landen in [Rules.warnings].
     */
    suspend fun load(project: Project): Rules {
        if (project.basePath == null) return Rules("", emptyList(), false)
        val settings = ProjectAssistantSettings.get(project)
        val candidates = buildList {
            settings.rulesPath?.takeIf { it.isNotBlank() }?.let { add(it.trim()) }
            if (settings.readAgentsMd) add("AGENTS.md")
        }.distinct()
        val parts = mutableListOf<String>()
        val sources = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val scoped = mutableListOf<ScopedRule>()
        val seen = HashSet<Path>()
        val policy = try {
            ProjectSandbox.get(project).policy()
        } catch (e: AccessDeniedException) {
            return Rules("", emptyList(), false, listOf("Projektregeln nicht geladen: ${e.message}"))
        }
        for (rel in candidates) {
            val (shown, text) = readCandidate(policy, rel, seen, warnings) ?: continue
            parts += "## Quelle: $shown\n$text"
            sources += shown
        }
        for (rel in ruleDirEntries(policy, warnings)) {
            val (shown, text) = readCandidate(policy, rel, seen, warnings) ?: continue
            val rule = parseRule(shown, text) ?: continue
            if (rule.apply == RuleApply.ALWAYS) {
                parts += "## Quelle: $shown\n${rule.text}"
                sources += shown
            } else {
                scoped += rule
            }
        }
        val joined = parts.joinToString("\n\n")
        val truncated = joined.length > MAX_CHARS
        return Rules(if (truncated) joined.take(MAX_CHARS) + "\n… [Regeln gekürzt]" else joined, sources, truncated, warnings, scoped)
    }

    /** Regel aus einer Datei im Regelordner; `null` bei leerem Inhalt. */
    internal fun parseRule(source: String, content: String): ScopedRule? {
        val parsed = Frontmatter.parse(content)
        val body = parsed.body.trim()
        if (body.isEmpty()) return null
        val patterns = (parsed.list("applies_to") + parsed.list("globs") + parsed.list("paths"))
            .flatMap { Frontmatter.splitList(it) }
            .distinct()
        val apply = when (parsed.value("apply")?.lowercase()) {
            "always", "immer" -> RuleApply.ALWAYS
            "manual", "manuell" -> RuleApply.MANUAL
            "files", "dateien" -> if (patterns.isEmpty()) RuleApply.MANUAL else RuleApply.FILES
            else -> if (patterns.isEmpty()) RuleApply.ALWAYS else RuleApply.FILES
        }
        val name = source.substringAfterLast('/').removeSuffix(".md").removeSuffix(".MD")
        return ScopedRule(name, source, apply, patterns, parsed.value("description"), body)
    }

    /** Markdown-Dateien im Regelordner (relativ zum Projekt, sortiert), sofern vorhanden und lesbar. */
    private suspend fun ruleDirEntries(policy: oo.assistant.sandbox.PathPolicy, warnings: MutableList<String>): List<String> {
        val dir = try {
            policy.resolveForRead(RULES_DIR)
        } catch (_: Exception) {
            return emptyList()
        }
        return withContext(Dispatchers.IO) {
            if (!Files.isDirectory(dir)) return@withContext emptyList()
            val names = try {
                Files.list(dir).use { stream ->
                    stream.map { it.fileName.toString() }
                        .filter { it.endsWith(".md", ignoreCase = true) }
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList()
                }
            } catch (e: Exception) {
                warnings += "Regelordner '$RULES_DIR' nicht lesbar: ${e.message ?: e.javaClass.simpleName}"
                return@withContext emptyList()
            }
            if (names.size > MAX_RULE_FILES) warnings += "Regelordner '$RULES_DIR': nur die ersten $MAX_RULE_FILES Dateien eingelesen."
            names.take(MAX_RULE_FILES).map { "$RULES_DIR/$it" }
        }
    }

    /** Liest eine Regeldatei durch die Sandbox; liefert (angezeigter Pfad, Text) oder `null`. */
    private suspend fun readCandidate(
        policy: oo.assistant.sandbox.PathPolicy,
        rel: String,
        seen: MutableSet<Path>,
        warnings: MutableList<String>,
    ): Pair<String, String>? {
        val path = try {
            policy.resolveForRead(rel)
        } catch (e: AccessDeniedException) {
            warnings += "Regeldatei '$rel' übersprungen: ${e.message}"
            return null
        } catch (e: Exception) {
            warnings += "Regeldatei '$rel' übersprungen: ungültiger Pfad (${e.message ?: e.javaClass.simpleName})"
            return null
        }
        if (!seen.add(path)) return null
        val shown = policy.relative(path).ifEmpty { rel }
        val file = withContext(Dispatchers.IO) {
            if (!Files.exists(path)) return@withContext null
            if (!Files.isRegularFile(path)) {
                warnings += "Regeldatei '$shown' übersprungen: keine reguläre Datei."
                return@withContext null
            }
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        } ?: return null
        if (file.isDirectory || !file.isValid) return null
        if (file.length > MAX_FILE_BYTES) {
            warnings += "Regeldatei '$shown' übersprungen: größer als ${MAX_FILE_BYTES / 1024} KB."
            return null
        }
        val text = readAction { readText(file) }?.trim() ?: return null
        if (text.contains('\u0000')) {
            warnings += "Regeldatei '$shown' übersprungen: keine Textdatei."
            return null
        }
        if (text.isEmpty()) return null
        return shown to text
    }

    private fun readText(file: VirtualFile): String? = try {
        ToolSupport.text(file)
    } catch (_: Exception) {
        null
    }
}

/**
 * Hängt eingeschränkte Regeln cache-schonend an: in den `<context>`-Block der nächsten Nutzernachricht bzw. an
 * das Tool-Ergebnis, das eine passende Datei betrifft – jeweils nur einmal pro Chat (bzw. erneut nach einer
 * Komprimierung, da die frühere Nachricht dann nicht mehr gesendet wird).
 */
object RuleInjection {
    /** Höchstlänge aller in einem Schritt angehängten Regeln. */
    const val MAX_CHARS = 20_000

    private val MARKER = Regex("""<project_rule name="([^"]+)"""")

    /** Namen der Regeln, die im aktuell gesendeten Verlauf bereits enthalten sind. */
    fun injectedNames(conversation: oo.assistant.chat.Conversation): Set<String> {
        val keepFrom = conversation.compaction?.keepFromIndex ?: 0
        val messages = synchronized(conversation) { conversation.messages.drop(keepFrom) }
        return injectedNames(messages.filter { it.sentToModel }.mapNotNull { it.content })
    }

    fun injectedNames(contents: List<String>): Set<String> =
        contents.flatMap { c -> MARKER.findAll(c).map { it.groupValues[1].lowercase() }.toList() }.toSet()

    /** Dateiregeln, die auf einen der [paths] passen und noch nicht in [exclude] stehen. */
    fun matching(rules: List<ScopedRule>, paths: Collection<String>, exclude: Set<String>): List<ScopedRule> =
        rules.filter { rule -> rule.name.lowercase() !in exclude && paths.any { rule.matches(it) } }

    fun render(rule: ScopedRule): String = buildString {
        append("<project_rule name=\"").append(rule.name.replace("\"", "'")).append('"')
        if (rule.patterns.isNotEmpty()) append(" applies_to=\"").append(rule.patterns.joinToString(", ").replace("\"", "'")).append('"')
        append(">\n").append(rule.text.trim()).append("\n</project_rule>\n")
    }

    /** Rendert [rules] bis [MAX_CHARS]; zu große Regeln werden gekürzt, weitere ausgelassen. */
    fun renderAll(rules: List<ScopedRule>): String {
        val sb = StringBuilder()
        for (rule in rules) {
            val rendered = render(rule)
            val room = MAX_CHARS - sb.length
            if (room <= 200) break
            if (rendered.length <= room) sb.append(rendered)
            else sb.append(render(rule.copy(text = rule.text.take(room - 200) + "\n… [Regel gekürzt]")))
        }
        return sb.toString()
    }
}

/** Wird beim Chat-Start einmal ermittelt und eingefroren (stabiler Cache-Präfix). */
object ProjectContextBuilder {

    suspend fun build(project: Project): String {
        val base = project.basePath ?: return "Projekt: ${project.name}"
        val sandbox = ProjectSandbox.get(project)
        val root = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(base)) }
        val sb = StringBuilder()
        sb.append("Project name: ").append(project.name).append('\n')
        sb.append("Paths are relative to the project root. Path separator: '/'.\n")
        if (root != null) {
            val topLevel = readAction {
                root.children.filter { sandbox.isReadAllowed(it) && !it.name.startsWith(".") }
                    .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                    .take(60)
                    .joinToString(", ") { if (it.isDirectory) it.name + "/" else it.name }
            }
            sb.append("Top-level entries: ").append(topLevel).append('\n')
            // Auch diese Dateien können gesperrt sein (Deny-Liste, .aiignore) oder per Symlink aus dem Projekt zeigen
            fun readable(name: String) = root.findChild(name)?.takeIf { sandbox.isReadAllowed(it) }
            readable("composer.json")?.let { composerInfo(it) }?.let { sb.append(it) }
            readable("package.json")?.let { packageJsonInfo(it) }?.let { sb.append(it) }
        }
        return sb.toString().trim()
    }

    private suspend fun composerInfo(file: VirtualFile): String? {
        val obj = parse(file) ?: return null
        val sb = StringBuilder("composer.json:")
        (obj["name"] as? JsonPrimitive)?.contentOrNull?.let { sb.append(" name=").append(it) }
        (obj["require"] as? JsonObject)?.let { req ->
            (req["php"] as? JsonPrimitive)?.contentOrNull?.let { sb.append(", php ").append(it) }
            val packages = req.keys.filter { it.contains('/') }.take(40)
            if (packages.isNotEmpty()) sb.append("\n  require: ").append(packages.joinToString(", ") { "$it ${(req[it] as? JsonPrimitive)?.contentOrNull.orEmpty()}" })
        }
        (obj["require-dev"] as? JsonObject)?.keys?.take(25)?.takeIf { it.isNotEmpty() }?.let { sb.append("\n  require-dev: ").append(it.joinToString(", ")) }
        (obj["autoload"] as? JsonObject)?.get("psr-4")?.let { sb.append("\n  autoload psr-4: ").append(it.toString().take(400)) }
        return sb.append('\n').toString()
    }

    private suspend fun packageJsonInfo(file: VirtualFile): String? {
        val obj = parse(file) ?: return null
        val deps = ((obj["dependencies"] as? JsonObject)?.keys.orEmpty() + (obj["devDependencies"] as? JsonObject)?.keys.orEmpty()).take(40)
        return if (deps.isEmpty()) null else "package.json dependencies: ${deps.joinToString(", ")}\n"
    }

    private suspend fun parse(file: VirtualFile): JsonObject? = try {
        val text = readAction { VfsUtilCore.loadText(file) }
        StreamAccumulator.json.parseToJsonElement(text).jsonObject
    } catch (_: Exception) {
        null
    }
}
