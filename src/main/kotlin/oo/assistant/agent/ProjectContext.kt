package oo.assistant.agent

import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileDocumentManager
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
import java.nio.file.Files
import java.nio.file.Path

/** Projektregeln aus Markdown (Standard: .oo-assistant/rules.md, optional AGENTS.md). */
object RulesLoader {
    const val MAX_CHARS = 30_000

    /** Größere Dateien werden nicht als Regeln eingelesen. */
    const val MAX_FILE_BYTES = 256 * 1024

    data class Rules(
        val text: String,
        val sources: List<String>,
        val truncated: Boolean,
        /** Übersprungene Kandidaten (gesperrt, außerhalb des Projekts, zu groß, kein Text …). */
        val warnings: List<String> = emptyList(),
    ) {
        val hash: Int get() = text.hashCode()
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
        val seen = HashSet<Path>()
        val policy = try {
            ProjectSandbox.get(project).policy()
        } catch (e: AccessDeniedException) {
            return Rules("", emptyList(), false, listOf("Projektregeln nicht geladen: ${e.message}"))
        }
        for (rel in candidates) {
            val path = try {
                policy.resolveForRead(rel)
            } catch (e: AccessDeniedException) {
                warnings += "Regeldatei '$rel' übersprungen: ${e.message}"
                continue
            } catch (e: Exception) {
                warnings += "Regeldatei '$rel' übersprungen: ungültiger Pfad (${e.message ?: e.javaClass.simpleName})"
                continue
            }
            if (!seen.add(path)) continue
            val shown = policy.relative(path).ifEmpty { rel }
            val file = withContext(Dispatchers.IO) {
                if (!Files.exists(path)) return@withContext null
                if (!Files.isRegularFile(path)) {
                    warnings += "Regeldatei '$shown' übersprungen: keine reguläre Datei."
                    return@withContext null
                }
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            } ?: continue
            if (file.isDirectory || !file.isValid) continue
            if (file.length > MAX_FILE_BYTES) {
                warnings += "Regeldatei '$shown' übersprungen: größer als ${MAX_FILE_BYTES / 1024} KB."
                continue
            }
            val text = readAction { readText(file) }?.trim() ?: continue
            if (text.contains('\u0000')) {
                warnings += "Regeldatei '$shown' übersprungen: keine Textdatei."
                continue
            }
            if (text.isEmpty()) continue
            parts += "## Quelle: $shown\n$text"
            sources += shown
        }
        val joined = parts.joinToString("\n\n")
        val truncated = joined.length > MAX_CHARS
        return Rules(if (truncated) joined.take(MAX_CHARS) + "\n… [Regeln gekürzt]" else joined, sources, truncated, warnings)
    }

    private fun readText(file: VirtualFile): String? = try {
        FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: VfsUtilCore.loadText(file)
    } catch (_: Exception) {
        null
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
            composerInfo(root)?.let { sb.append(it) }
            packageJsonInfo(root)?.let { sb.append(it) }
        }
        return sb.toString().trim()
    }

    private suspend fun composerInfo(root: VirtualFile): String? {
        val file = root.findChild("composer.json") ?: return null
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

    private suspend fun packageJsonInfo(root: VirtualFile): String? {
        val file = root.findChild("package.json") ?: return null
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
