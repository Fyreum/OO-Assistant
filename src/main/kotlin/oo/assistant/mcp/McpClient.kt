package oo.assistant.mcp

import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import oo.assistant.llm.IdeHttp
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

open class McpException(message: String, val status: Int? = null, cause: Throwable? = null) : RuntimeException(message, cause)

/** Server kennt die Sitzung nicht mehr (HTTP 404 mit Session-ID) – neu initialisieren. */
class McpSessionExpired : McpException("MCP-Sitzung abgelaufen", 404)

/** Tool eines MCP-Servers (aus `tools/list`). */
data class McpTool(
    val name: String,
    val title: String?,
    val description: String,
    val inputSchema: JsonObject,
    /** `annotations.readOnlyHint`; null = nicht angegeben. */
    val readOnly: Boolean?,
)

data class McpCallResult(val text: String, val isError: Boolean)

/**
 * Minimaler MCP-Client für den Transport „Streamable HTTP“ (Spezifikation 2025-03-26 / 2025-06-18): JSON-RPC per POST,
 * Antwort als JSON oder Server-Sent Events, Sitzung über `Mcp-Session-Id`. Unterstützt nur, was der Agent braucht:
 * `initialize`, `tools/list`, `tools/call`. Anfragen des Servers an den Client (Sampling, Elicitation, Roots) werden
 * mit „nicht unterstützt“ beantwortet. Es werden keine Prozesse gestartet (kein stdio-Transport).
 */
class McpClient(
    url: String,
    private val authHeader: String,
    private val authValue: String,
    private val timeout: Duration,
) {
    private val endpoint: URI = parseUrl(url)
    private val ids = AtomicLong()
    private val initLock = Mutex()

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var protocolVersion: String? = null

    @Volatile
    private var initialized = false

    /** Name und Version des Servers aus `initialize`. */
    @Volatile
    var serverInfo: String? = null
        private set

    suspend fun listTools(): List<McpTool> {
        val tools = mutableListOf<McpTool>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val result = call("tools/list", buildJsonObject { cursor?.let { c -> put("cursor", c) } })
            (result["tools"] as? JsonArray)?.forEach { element -> parseTool(element)?.let { tools += it } }
            cursor = result.str("nextCursor")
            if (cursor.isNullOrBlank()) return tools
        }
        return tools
    }

    suspend fun callTool(name: String, arguments: JsonObject): McpCallResult {
        val result = call("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        })
        return toCallResult(result)
    }

    /** Sitzung beenden (optional laut Spezifikation, Fehler werden ignoriert). */
    suspend fun close() {
        val session = sessionId ?: return
        sessionId = null
        initialized = false
        try {
            val request = base().header(SESSION_HEADER, session).DELETE().build()
            runInterruptible(Dispatchers.IO) { IdeHttp.client().send(request, HttpResponse.BodyHandlers.discarding()) }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ JSON-RPC

    private suspend fun ensureInitialized() {
        if (initialized) return
        initLock.withLock { if (!initialized) initialize() }
    }

    private suspend fun initialize() {
        sessionId = null
        protocolVersion = null
        val result = rpc("initialize", buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", "oo-assistant")
                put("version", "1")
            }
        })
        protocolVersion = result.str("protocolVersion") ?: PROTOCOL_VERSION
        serverInfo = (result["serverInfo"] as? JsonObject)?.let { listOfNotNull(it.str("name"), it.str("version")).joinToString(" ") }
        notifyServer("notifications/initialized")
        initialized = true
    }

    /** Anfrage mit einmaliger Neu-Initialisierung, wenn der Server die Sitzung verworfen hat. */
    private suspend fun call(method: String, params: JsonObject): JsonObject {
        ensureInitialized()
        return try {
            rpc(method, params)
        } catch (_: McpSessionExpired) {
            initLock.withLock {
                initialized = false
                initialize()
            }
            rpc(method, params)
        }
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        val id = ids.incrementAndGet()
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val request = base()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
            .build()
        val response = send(request)
        val stream = response.body()
        try {
            checkStatus(response, stream)
            response.headers().firstValue(SESSION_HEADER).ifPresent { sessionId = it }
            val contentType = response.headers().firstValue("Content-Type").orElse("").lowercase()
            val message = if (contentType.startsWith("text/event-stream")) {
                readEvents(stream, id)
            } else {
                parseObject(readLimited(stream))
            }
            return resultOf(message, method)
        } finally {
            runCatching { stream.close() }
        }
    }

    private suspend fun notifyServer(method: String) {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
        }
        val request = base()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
            .build()
        val response = send(request)
        response.body().use { checkStatus(response, it) }
    }

    private fun base(): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
        sessionId?.let { builder.header(SESSION_HEADER, it) }
        protocolVersion?.let { builder.header(VERSION_HEADER, it) }
        if (authHeader.isNotBlank() && authValue.isNotBlank()) {
            try {
                builder.header(authHeader.trim(), authValue.trim())
            } catch (e: IllegalArgumentException) {
                throw McpException("Ungültiger Header „$authHeader“: ${e.message}")
            }
        }
        return builder
    }

    private suspend fun send(request: HttpRequest): HttpResponse<InputStream> = runInterruptible(Dispatchers.IO) {
        try {
            IdeHttp.client().send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: javax.net.ssl.SSLException) {
            throw McpException(IdeHttp.tlsHint(e), cause = e)
        } catch (e: java.net.ConnectException) {
            throw McpException("Server nicht erreichbar (${request.uri().host}). URL und Proxy-Einstellungen der IDE prüfen.", cause = e)
        } catch (e: java.net.http.HttpTimeoutException) {
            throw McpException("Zeitüberschreitung (${timeout.toSeconds()} s).", cause = e)
        } catch (e: java.io.IOException) {
            throw McpException("Verbindung fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}", cause = e)
        }
    }

    private fun checkStatus(response: HttpResponse<InputStream>, stream: InputStream) {
        val status = response.statusCode()
        if (status in 200..299) return
        if (status == 404 && sessionId != null) throw McpSessionExpired()
        val detail = runCatching { readLimited(stream, 2_000) }.getOrDefault("").trim().take(300)
        val hint = when (status) {
            in 300..399 -> " – Weiterleitung nach ${response.headers().firstValue("Location").orElse("?")} (wird nicht verfolgt, URL prüfen)"
            401, 403 -> " – Anmeldung abgelehnt (Header bzw. Token prüfen; OAuth wird nicht unterstützt)"
            404, 405 -> " – Endpunkt unbekannt (URL des Streamable-HTTP-Endpunkts prüfen, meist …/mcp)"
            407 -> " – Proxy-Authentifizierung in den IDE-Einstellungen prüfen"
            else -> ""
        }
        throw McpException("HTTP $status$hint" + if (detail.isNotEmpty()) ": $detail" else "", status)
    }

    /**
     * Liest Server-Sent Events, bis die Antwort mit [id] eintrifft. Benachrichtigungen (Fortschritt, Logs) werden
     * übersprungen, Anfragen des Servers abgelehnt. Ein Wächter schließt den Stream bei Abbruch oder Zeitüberschreitung.
     */
    private suspend fun readEvents(stream: InputStream, id: Long): JsonObject = coroutineScope {
        val timedOut = AtomicBoolean(false)
        val watcher = launch {
            try {
                delay(timeout.toMillis())
                timedOut.set(true)
            } finally {
                runCatching { stream.close() }
            }
        }
        try {
            val found = runInterruptible(Dispatchers.IO) {
                var answer: JsonObject? = null
                SseReader(BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8))).forEachEvent { data ->
                    val message = runCatching { parseObject(data) }.getOrNull() ?: return@forEachEvent true
                    val messageId = (message["id"] as? JsonPrimitive)?.longOrNull
                    when {
                        message.containsKey("method") && message["id"] != null -> {
                            rejectServerRequest(message["id"]!!)
                            true
                        }
                        messageId == id && (message.containsKey("result") || message.containsKey("error")) -> {
                            answer = message
                            false
                        }
                        else -> true
                    }
                }
                answer
            }
            found ?: throw McpException("Server hat die Antwort nicht gesendet (Stream beendet).")
        } catch (e: java.io.IOException) {
            ensureActive()
            if (timedOut.get()) throw McpException("Zeitüberschreitung (${timeout.toSeconds()} s).", cause = e)
            throw McpException("Verbindung abgebrochen: ${e.message}", cause = e)
        } finally {
            watcher.cancel()
        }
    }

    /** Sampling, Elicitation usw. bietet der Client nicht an (siehe leere `capabilities`). */
    private fun rejectServerRequest(requestId: JsonElement) {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            putJsonObject("error") {
                put("code", -32601)
                put("message", "Not supported by this client")
            }
        }
        try {
            val request = base()
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build()
            IdeHttp.client().send(request, HttpResponse.BodyHandlers.discarding())
        } catch (e: Exception) {
            LOG.info("MCP: Ablehnung einer Server-Anfrage fehlgeschlagen: ${e.message}")
        }
    }

    private fun resultOf(message: JsonObject, method: String): JsonObject {
        (message["error"] as? JsonObject)?.let { error ->
            val code = (error["code"] as? JsonPrimitive)?.contentOrNull
            throw McpException("$method: ${error.str("message") ?: "Fehler"}" + (code?.let { " (Code $it)" } ?: ""))
        }
        return message["result"] as? JsonObject ?: throw McpException("$method: Antwort ohne Ergebnis")
    }

    companion object {
        private val LOG = logger<McpClient>()
        const val PROTOCOL_VERSION = "2025-06-18"
        private const val SESSION_HEADER = "Mcp-Session-Id"
        private const val VERSION_HEADER = "MCP-Protocol-Version"
        private const val MAX_PAGES = 20
        private const val MAX_BODY_CHARS = 8_000_000
        internal val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parseUrl(url: String): URI {
            val uri = try {
                URI.create(url.trim())
            } catch (e: IllegalArgumentException) {
                throw McpException("Ungültige URL: ${e.message}")
            }
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                throw McpException("URL muss mit http:// oder https:// beginnen und einen Host enthalten.")
            }
            return uri
        }

        internal fun parseObject(text: String): JsonObject =
            json.parseToJsonElement(text) as? JsonObject ?: throw McpException("Antwort ist kein JSON-Objekt")

        private fun readLimited(stream: InputStream, max: Int = MAX_BODY_CHARS): String {
            val reader = InputStreamReader(stream, StandardCharsets.UTF_8)
            val sb = StringBuilder()
            val buffer = CharArray(8192)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                sb.appendRange(buffer, 0, n)
                if (sb.length > max) throw McpException("Antwort zu groß")
            }
            return sb.toString()
        }

        internal fun parseTool(element: JsonElement): McpTool? {
            val obj = element as? JsonObject ?: return null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return null
            val annotations = obj["annotations"] as? JsonObject
            return McpTool(
                name = name,
                title = obj.str("title") ?: annotations?.str("title"),
                description = obj.str("description").orEmpty(),
                inputSchema = obj["inputSchema"] as? JsonObject ?: JsonObject(emptyMap()),
                readOnly = (annotations?.get("readOnlyHint") as? JsonPrimitive)?.booleanOrNull,
            )
        }

        /** Ergebnis eines Tool-Aufrufs als Text (Bilder und Audio nur als Hinweis). */
        internal fun toCallResult(result: JsonObject): McpCallResult {
            val parts = (result["content"] as? JsonArray).orEmpty().mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                when (obj.str("type")) {
                    "text" -> obj.str("text")
                    "image", "audio" -> "[${obj.str("type")} (${obj.str("mimeType") ?: "?"}) – nicht übernommen]"
                    "resource" -> (obj["resource"] as? JsonObject)?.let { r -> r.str("text") ?: "[Ressource ${r.str("uri") ?: ""}]" }
                    "resource_link" -> "[Link: ${obj.str("name") ?: ""} ${obj.str("uri") ?: ""}]".replace("  ", " ")
                    else -> null
                }
            }
            val text = parts.joinToString("\n\n").ifBlank { result["structuredContent"]?.toString().orEmpty() }.ifBlank { "(leer)" }
            val isError = (result["isError"] as? JsonPrimitive)?.booleanOrNull == true
            return McpCallResult(text, isError)
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Server-Sent Events zeilenweise: `data:`-Zeilen sammeln, Leerzeile beendet ein Ereignis. */
internal class SseReader(private val reader: BufferedReader) {
    /** [onEvent] liefert `false`, um das Lesen zu beenden. */
    fun forEachEvent(onEvent: (String) -> Boolean) {
        val data = StringBuilder()
        var total = 0L
        while (true) {
            val line = reader.readLine()
            if (line == null) {
                if (data.isNotEmpty()) onEvent(data.toString())
                return
            }
            total += line.length
            if (total > 8_000_000) throw McpException("Antwort zu groß")
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) {
                        val event = data.toString()
                        data.setLength(0)
                        if (!onEvent(event)) return
                    }
                }
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").removePrefix(" "))
                }
                else -> Unit
            }
        }
    }
}
