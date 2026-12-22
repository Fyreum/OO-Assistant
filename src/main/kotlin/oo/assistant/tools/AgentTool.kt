package oo.assistant.tools

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import oo.assistant.changes.ChangeTracker
import oo.assistant.sandbox.ProjectSandbox
import oo.assistant.sandbox.ToolInputException
import oo.assistant.settings.AssistantSettingsState

/**
 * READ: in allen Modi; WRITE: Code- und Orchestrator-Modus (bzw. umsetzende Sub-Agenten); DELEGATE: startet
 * Sub-Agenten, nur im Analyse- und Orchestrator-Modus (und nie innerhalb eines Sub-Agenten).
 */
enum class ToolAccess { READ, WRITE, DELEGATE }

data class ToolResult(
    val text: String,
    val isError: Boolean = false,
    val summary: String? = null,
    /** Nur `run_subagents`: Verläufe der Sub-Agenten für die Anzeige (gehen nicht an das Modell). */
    val subagents: List<oo.assistant.chat.SubagentTranscript> = emptyList(),
) {
    companion object {
        fun error(message: String) = ToolResult(message, isError = true, summary = "Fehler")
    }
}

/**
 * Ein Werkzeug für den Agenten. Schema ist MCP-/OpenAI-kompatibel (JSON Schema),
 * damit interne Tools und spätere externe MCP-Tools gleich behandelt werden.
 */
interface AgentTool {
    val name: String
    val description: String
    val inputSchema: JsonObject
    val access: ToolAccess

    /** Destruktive Tools (Löschen, Verschieben) können eine Bestätigung verlangen. */
    val destructive: Boolean get() = false

    /**
     * Schreibt nur Projektdateien und meldet jede vorher über [ToolContext.beforeWrite] an – damit lässt es sich auf
     * einen Schreibbereich ([ToolContext.writeScope]) begrenzen. Schreibende Tools ohne diese Zusage (z. B. MCP) sind
     * für Sub-Agenten mit Schreibbereich gesperrt.
     */
    val scopedWrites: Boolean get() = false

    suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult

    /** Obergrenze für das Ergebnis im Verlauf (Zeichen); Sub-Agenten liefern mehrere Berichte auf einmal. */
    fun maxResultChars(settings: AssistantSettingsState): Int = settings.maxToolResultChars + 2000

    /** Kurzbeschreibung für die Tool-Karte im Chat. */
    fun describeCall(args: JsonObject): String = args.entries.take(2).joinToString(" ") { (_, v) ->
        (v as? JsonPrimitive)?.contentOrNull?.take(60) ?: v.toString().take(60)
    }
}

/** Erweiterungspunkt: optionale Module (PHP, VCS, MCP) steuern weitere Tools bei. */
interface AgentToolProvider {
    fun tools(project: Project): List<AgentTool>

    companion object {
        val EP_NAME: ExtensionPointName<AgentToolProvider> = ExtensionPointName.create("oo.assistant.toolProvider")
    }
}

class ToolContext(
    val project: Project,
    val sandbox: ProjectSandbox,
    val changes: ChangeTracker,
    val runId: Int,
    val conversationId: String,
    val settings: AssistantSettingsState,
    val readCache: ReadCache,
    val callNumber: Int,
    val confirm: suspend (String) -> Boolean,
    /** Rückfrage an den Nutzer; wartet auf die Antwort (siehe [AskUserTool]). */
    val askUser: suspend (List<oo.assistant.chat.UserQuestion>) -> oo.assistant.chat.QuestionResponse = { oo.assistant.chat.QuestionResponse.Unavailable },
    /** ID des laufenden Tool-Aufrufs (z. B. für Fortschrittsanzeigen). */
    val callId: String = "",
    /** Startet Sub-Agenten; `null` innerhalb eines Sub-Agenten (keine Verschachtelung). */
    val subagents: oo.assistant.agent.SubagentLauncher? = null,
    /** Schreibbereich (umsetzender Sub-Agent); `null` = unbeschränkt (nur die Sandbox gilt). */
    val writeScope: oo.assistant.sandbox.WriteScope? = null,
    /** Urheber der Änderungen für das Review (Titel des Sub-Agenten); `null` = Haupt-Agent. */
    val changeLabel: String? = null,
    /** Wird vor jeder angemeldeten Änderung aufgerufen: relativer Pfad, Inhalt davor (`null` = neue Datei). */
    val onWrite: ((String, String?) -> Unit)? = null,
    /** Wie [confirm], mit beliebig langen Details, die der Nutzer vollständig einsehen kann. */
    val confirmDetails: suspend (message: String, details: String) -> Boolean = { message, details -> confirm("$message\n\n$details") },
)

/**
 * Pfad zum Schreiben auflösen: Sandbox (Sperrlisten, Projekt-Root, Symlinks) und danach der Schreibbereich – geprüft
 * wird das tatsächliche Ziel, `../`, Symlinks, Junctions oder 8.3-Kurznamen führen also nicht hinaus.
 */
fun ToolContext.resolveForWrite(input: String): java.nio.file.Path {
    val path = sandbox.resolveForWrite(input)
    checkWriteScope(sandbox.policy().relative(path))
    return path
}

/** Wirft [oo.assistant.sandbox.AccessDeniedException], wenn [relPath] außerhalb des Schreibbereichs liegt. */
fun ToolContext.checkWriteScope(relPath: String) {
    val scope = writeScope ?: return
    val policy = sandbox.policy()
    if (!scope.allows(policy.realRelative(policy.root.resolve(relPath)))) {
        throw oo.assistant.sandbox.AccessDeniedException(
            "'$relPath' liegt außerhalb deines Schreibbereichs (${scope.describe()}). Ändere die Datei nicht und baue keine " +
                "Umgehung (keine Kopien, Adapter oder Kompatibilitätsschichten). Ist die Änderung nötig, führe sie in deinem " +
                "Bericht unter „Offene Punkte“ mit der genauen Änderung auf – der Orchestrator übernimmt sie.",
        )
    }
}

/**
 * Muss vor jeder Änderung an [relPath] aufgerufen werden: prüft den Schreibbereich und meldet die Datei für das Review
 * an (ohne Anmeldung keine Änderung im Review – damit ist dies die eine Stelle, die jede Änderung passiert).
 * [enforceScope] = false nur für Folgen einer schon geprüften Änderung (z. B. von einer Umbenennung mit umbenannte Datei).
 */
fun ToolContext.beforeWrite(relPath: String, currentContent: String?, enforceScope: Boolean = true) {
    if (enforceScope) checkWriteScope(relPath)
    changes.beforeChange(relPath, currentContent, runId, conversationId, author = changeLabel)
    onWrite?.invoke(relPath, currentContent)
}

/**
 * Merkt sich gelesene Bereiche je Chat. Liest das Modell einen unveränderten Bereich erneut,
 * wird nur ein Verweis zurückgegeben (spart Tokens, verändert keinen Verlauf).
 */
class ReadCache {
    private data class Entry(val stamp: Long, val callNumber: Int)

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun check(key: String, stamp: Long): Int? = entries[key]?.takeIf { it.stamp == stamp }?.callNumber

    @Synchronized
    fun remember(key: String, stamp: Long, callNumber: Int) {
        entries[key] = Entry(stamp, callNumber)
    }

    /** Einträge verwerfen, deren Ergebnis nicht im Verlauf steht (abgebrochene Aufrufe). */
    @Synchronized
    fun forget(callNumber: Int) {
        entries.values.removeIf { it.callNumber == callNumber }
    }

    @Synchronized
    fun clear() = entries.clear()
}

// ------------------------------------------------------------------ Schema-DSL

class SchemaBuilder {
    private val properties = LinkedHashMap<String, JsonObject>()
    private val required = mutableListOf<String>()

    fun string(name: String, description: String, required: Boolean = true) =
        prop(name, "string", description, required)

    fun integer(name: String, description: String, required: Boolean = false) =
        prop(name, "integer", description, required)

    fun boolean(name: String, description: String, required: Boolean = false) =
        prop(name, "boolean", description, required)

    fun enum(name: String, description: String, values: List<String>, required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "string")
            put("description", description)
            putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } }
        }
        if (required) this.required += name
    }

    fun array(name: String, description: String, items: JsonObject, required: Boolean = true) {
        properties[name] = buildJsonObject {
            put("type", "array")
            put("description", description)
            put("items", items)
        }
        if (required) this.required += name
    }

    private fun prop(name: String, type: String, description: String, required: Boolean) {
        properties[name] = buildJsonObject {
            put("type", type)
            put("description", description)
        }
        if (required) this.required += name
    }

    fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { properties.forEach { (k, v) -> put(k, v) } }
        putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        put("additionalProperties", false)
    }
}

fun schema(block: SchemaBuilder.() -> Unit): JsonObject = SchemaBuilder().apply(block).build()

// ------------------------------------------------------------------ Argument-Helfer

fun JsonObject.reqString(key: String): String =
    optString(key) ?: throw ToolInputException("Parameter '$key' fehlt.")

fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

fun JsonObject.optInt(key: String): Int? {
    val p = this[key] as? JsonPrimitive ?: return null
    return p.intOrNull ?: p.contentOrNull?.trim()?.toIntOrNull()
}

fun JsonObject.optBool(key: String): Boolean? {
    val p = this[key] as? JsonPrimitive ?: return null
    return p.booleanOrNull ?: p.contentOrNull?.toBooleanStrictOrNull()
}

fun JsonObject.optArray(key: String): JsonArray? = this[key] as? JsonArray
