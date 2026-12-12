package oo.assistant.mcp

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import oo.assistant.settings.AssistantSettings
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Wie die Tools eines Servers eingestuft werden (lesend = in allen Modi, schreibend = nur Code-Modus). */
@Serializable
enum class McpAccess(val label: String) {
    /** `readOnlyHint` des Servers: gekennzeichnete Tools lesend, alle anderen schreibend. */
    ANNOTATIONS("Nach Kennzeichnung des Servers (readOnlyHint)"),
    /** Alle Tools lesend – nur für Server, die nichts verändern können (z. B. reine Suche). */
    READ("Alle Tools lesend (Server kann nichts ändern)"),
    /** Alle Tools schreibend: nur im Code-Modus. */
    WRITE("Alle Tools schreibend (nur Code-Modus)"),
    ;

    override fun toString() = label
}

/**
 * Ein MCP-Server mit Streamable-HTTP-Transport. Der Wert des Auth-Headers (z. B. `Bearer <Token>`) liegt im
 * Passwortspeicher der IDE ([McpSecrets]), nie in den XML-Einstellungen.
 */
@Serializable
data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    /** Header für die Anmeldung, z. B. `Authorization` oder `X-API-Key`; leer = ohne Anmeldung. */
    val authHeader: String = "Authorization",
    val access: McpAccess = McpAccess.ANNOTATIONS,
    /** Schreibende Tools vor jedem Aufruf bestätigen lassen. */
    val confirmWrites: Boolean = true,
    /** Namen von Tools, die der Agent nicht sehen soll. */
    val disabledTools: List<String> = emptyList(),
) {
    /** Kurzname für Tool-Namen (`mcp__<slug>__<tool>`). */
    val slug: String get() = McpNames.slug(name).ifEmpty { "server" }
}

object McpSettings {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = ListSerializer(McpServerConfig.serializer())
    private val LOG = logger<McpSettings>()

    fun servers(): List<McpServerConfig> {
        val raw = AssistantSettings.get().mcpServersJson.orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString(serializer, raw)
        } catch (e: Exception) {
            LOG.warn("MCP-Server-Einstellungen defekt", e)
            emptyList()
        }
    }

    fun save(servers: List<McpServerConfig>) {
        AssistantSettings.get().mcpServersJson = if (servers.isEmpty()) "" else json.encodeToString(serializer, servers)
    }
}

/** Auth-Header-Werte im Passwortspeicher (pro Server-ID). */
object McpSecrets {
    private val cache = ConcurrentHashMap<String, String>()

    private fun attributes(id: String) = CredentialAttributes(generateServiceName("OO-Assistant", "mcp-$id"))

    /** Blockiert ggf. (PasswordSafe) – nicht im EDT ohne Fortschrittsanzeige aufrufen. */
    fun load(id: String): String {
        cache[id]?.let { return it }
        val value = PasswordSafe.instance.get(attributes(id))?.getPasswordAsString().orEmpty()
        cache[id] = value
        return value
    }

    /** Cache sofort, Passwortspeicher im Hintergrund (kann blockieren, z. B. KeePass). */
    fun save(id: String, value: String) {
        cache[id] = value
        val credentials = if (value.isBlank()) null else Credentials("mcp", value)
        ApplicationManager.getApplication().executeOnPooledThread { PasswordSafe.instance.set(attributes(id), credentials) }
    }

    fun delete(id: String) {
        cache[id] = ""
        ApplicationManager.getApplication().executeOnPooledThread { PasswordSafe.instance.set(attributes(id), null) }
    }
}

/** Tool-Namen für die LLM-APIs: `^[a-zA-Z0-9_-]{1,64}$`. */
object McpNames {
    private const val MAX = 64

    fun slug(text: String): String =
        text.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').take(24)

    fun toolName(server: McpServerConfig, tool: String): String {
        val name = "mcp__" + server.slug + "__" + tool.replace(Regex("[^A-Za-z0-9_-]+"), "_")
        if (name.length <= MAX) return name
        // Zu lang: kürzen und mit Hash eindeutig halten (deterministisch – Cache-Präfix bleibt stabil)
        val hash = Integer.toHexString((server.id + "/" + tool).hashCode()).padStart(8, '0')
        return name.take(MAX - 9) + "_" + hash
    }
}
