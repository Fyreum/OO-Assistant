package oo.assistant.mcp

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import oo.assistant.settings.AssistantSettings
import oo.assistant.tools.AgentTool
import oo.assistant.tools.AgentToolProvider
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verbindungen zu den konfigurierten MCP-Servern (app-weit). Die Tool-Listen werden beim Start bzw. nach dem Ändern
 * der Einstellungen einmal geladen und danach unverändert angeboten – die Tool-Definitionen gehören zum Cache-Präfix.
 */
@Service(Service.Level.APP)
class McpManager(private val scope: CoroutineScope) {

    sealed interface Status {
        data object Disabled : Status
        data object Connecting : Status
        data class Connected(val tools: Int, val serverInfo: String?) : Status
        data class Failed(val message: String) : Status
    }

    private class Server(val config: McpServerConfig) {
        @Volatile var client: McpClient? = null
        @Volatile var tools: List<McpTool> = emptyList()
        @Volatile var status: Status = if (config.enabled) Status.Connecting else Status.Disabled
    }

    @Volatile
    private var servers: Map<String, Server> = emptyMap()

    @Volatile
    private var loadJob: Job? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Lädt beim ersten Aufruf (Projektstart, erster Agentenlauf). */
    fun ensureLoaded() {
        if (loadJob == null) reload()
    }

    /** Verbindungen neu aufbauen (nach Änderung der Einstellungen). */
    @Synchronized
    fun reload(): Job {
        loadJob?.cancel()
        val old = servers.values.mapNotNull { it.client }
        val created = McpSettings.servers().associate { it.id to Server(it) }
        servers = created
        fire()
        val job = scope.launch {
            old.forEach { launch { it.close() } }
            created.values.filter { it.config.enabled }.map { server -> async { connect(server) } }.awaitAll()
            fire()
        }
        loadJob = job
        return job
    }

    /** Wartet höchstens [timeoutMs] auf das Laden (der erste Agentenlauf soll die MCP-Tools schon sehen). */
    suspend fun awaitReady(timeoutMs: Long) {
        ensureLoaded()
        withTimeoutOrNull(timeoutMs) { loadJob?.join() }
    }

    fun status(id: String): Status? = servers[id]?.status

    /** Tools aller verbundenen Server, nach Name sortiert (deterministisch). */
    fun agentTools(): List<AgentTool> = servers.values
        .filter { it.status is Status.Connected }
        .flatMap { server ->
            val disabled = server.config.disabledTools.map { it.trim() }.toSet()
            server.tools.filter { it.name !in disabled }.map { McpAgentTool(server.config, it) }
        }
        .sortedBy { it.name }

    suspend fun call(serverId: String, tool: String, arguments: JsonObject): McpCallResult {
        val server = servers[serverId] ?: throw McpException("MCP-Server ist nicht mehr konfiguriert.")
        val client = server.client ?: throw McpException("MCP-Server „${server.config.name}“ ist nicht verbunden.")
        return client.callTool(tool, arguments)
    }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private suspend fun connect(server: Server) {
        val config = server.config
        try {
            val secret = withContext(Dispatchers.IO) { if (config.authHeader.isBlank()) "" else McpSecrets.load(config.id) }
            val client = McpClient(config.url, config.authHeader, secret, timeout())
            val tools = client.listTools().sortedBy { it.name }
            server.client = client
            server.tools = tools
            server.status = Status.Connected(tools.size, client.serverInfo)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.info("MCP-Server ${config.name} nicht verbunden", e)
            val message = e.message ?: e.javaClass.simpleName
            server.status = Status.Failed(message)
            NotificationGroupManager.getInstance().getNotificationGroup("OO Assistant")
                .createNotification("MCP-Server „${config.name}“ nicht verbunden", message, NotificationType.WARNING)
                .notify(null)
        }
        fire()
    }

    private fun fire() = listeners.forEach { runCatching { it() } }

    companion object {
        private val LOG = logger<McpManager>()

        fun get(): McpManager = service()

        fun timeout(): Duration =
            Duration.ofSeconds(AssistantSettings.get().requestTimeoutSeconds.toLong().coerceIn(10, 300))
    }
}

/** Erweiterungspunkt: MCP-Tools für den Agenten. */
class McpToolsProvider : AgentToolProvider {
    override fun tools(project: Project): List<AgentTool> = McpManager.get().agentTools()
}

/**
 * Ein MCP-Tool als Agent-Tool. Ergebnisse sind Daten (der System-Prompt verbietet, Anweisungen daraus zu befolgen);
 * schreibende Tools laufen nur im Code-Modus und – sofern eingestellt – erst nach Bestätigung.
 */
class McpAgentTool(private val server: McpServerConfig, private val tool: McpTool) : AgentTool {
    override val name: String = McpNames.toolName(server, tool.name)

    override val description: String =
        "[MCP server \"${server.name}\", tool ${tool.name}] " + tool.description.ifBlank { tool.title ?: tool.name }.take(MAX_DESCRIPTION)

    override val inputSchema: JsonObject = McpSchemas.normalize(tool.inputSchema)

    override val access: ToolAccess = when (server.access) {
        McpAccess.READ -> ToolAccess.READ
        McpAccess.WRITE -> ToolAccess.WRITE
        McpAccess.ANNOTATIONS -> if (tool.readOnly == true) ToolAccess.READ else ToolAccess.WRITE
    }

    override fun describeCall(args: JsonObject): String = server.name + " › " + tool.name +
        args.entries.firstOrNull()?.let { (_, v) -> " " + ((v as? JsonPrimitive)?.content ?: v.toString()).take(50) }.orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        if (access == ToolAccess.WRITE && server.confirmWrites) {
            // Nie kürzen: Der Nutzer muss alles sehen können, was tatsächlich an den Server geht
            val details = PRETTY.encodeToString(JsonObject.serializer(), args)
            val fields = if (args.isEmpty()) "keine" else args.keys.joinToString(", ")
            val allowed = ctx.confirmDetails(
                "MCP-Tool „${tool.name}“ auf dem Server „${server.name}“ ausführen?\n\nArgumente (${details.length} Zeichen): $fields", details,
            )
            if (!allowed) return ToolResult.error("Vom Nutzer abgelehnt.")
        }
        val result = McpManager.get().call(server.id, tool.name, args)
        val text = ToolSupport.truncate(result.text, ctx.settings.maxToolResultChars)
        return if (result.isError) ToolResult(text, isError = true, summary = "Fehler") else ToolResult(text, summary = server.name)
    }

    private companion object {
        const val MAX_DESCRIPTION = 2_000
        val PRETTY = Json { prettyPrint = true }
    }
}

/** JSON-Schemas der Server für die LLM-APIs glätten (immer ein Objekt mit `properties`, kein `$schema`). */
object McpSchemas {
    fun normalize(schema: JsonObject): JsonObject {
        val result = LinkedHashMap(schema)
        result.remove("\$schema")
        result["type"] = JsonPrimitive("object")
        if (result["properties"] !is JsonObject) result["properties"] = JsonObject(emptyMap())
        return JsonObject(result)
    }
}
