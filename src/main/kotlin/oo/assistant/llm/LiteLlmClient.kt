package oo.assistant.llm

import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.CredentialsStore
import oo.assistant.settings.LiteLlmConnection
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * OpenAI-kompatibler Client für den firmeninternen LiteLLM-Proxy.
 * Nutzt Proxy-, Proxy-Auth- und Zertifikatseinstellungen der IDE
 * (Firmen-CA / TLS-Interception funktionieren dadurch ohne Zusatzkonfiguration).
 */
class LiteLlmClient(private val connection: LiteLlmConnection) {

    init {
        if (!connection.isComplete) {
            throw LlmException("LiteLLM-URL oder API-Key fehlt. Bitte unter Einstellungen › Tools › OO Assistant eintragen.")
        }
    }

    private val timeout: Duration get() = Duration.ofSeconds(AssistantSettings.get().requestTimeoutSeconds.toLong().coerceAtLeast(10))

    /**
     * Streamt eine Chat-Completion. [onTextDelta] und [onReasoningDelta] (Gedankengang des Modells) werden im
     * IO-Thread aufgerufen, [onActivity] jeweils davor (je Anfrageversuch und Datenpaket, auch ohne Text).
     */
    suspend fun streamChat(
        body: JsonObject,
        onReasoningDelta: (String) -> Unit = {},
        onActivity: (StreamActivity) -> Unit = {},
        onTextDelta: (String) -> Unit = {},
    ): CompletionResult = withContext(Dispatchers.IO) {
        val streamingBody = JsonObject(body + mapOf(
            "stream" to JsonPrimitive(true),
            "stream_options" to buildJsonObject { put("include_usage", true) },
        ))
        val idle = idleTimeoutOverride ?: timeout
        var attempt = 0
        while (true) {
            attempt++
            val accumulator = StreamAccumulator()
            var receivedData = false
            onActivity(StreamActivity.REQUEST)
            try {
                val response = send(post("/chat/completions", streamingBody.toString()))
                if (response.statusCode() !in 200..299) {
                    val errorText = response.body().use { it.readBytes().toString(StandardCharsets.UTF_8) }
                    throw httpError(response.statusCode(), errorText, response.location())
                }
                readLines(response.body(), idle) { line ->
                    val delta = accumulator.acceptLine(line)
                    if (line.startsWith("data:")) {
                        val thinking = accumulator.lastWasThinking
                        val toolCall = accumulator.lastWasToolCall
                        if (thinking) onActivity(StreamActivity.THINKING)
                        if (delta != null) onActivity(StreamActivity.TEXT)
                        if (toolCall) onActivity(StreamActivity.TOOL_CALL)
                        if (!thinking && !toolCall && delta == null) onActivity(StreamActivity.CHUNK)
                    }
                    accumulator.lastReasoningDelta?.let {
                        receivedData = true
                        onReasoningDelta(it)
                    }
                    if (delta != null) {
                        receivedData = true
                        onTextDelta(delta)
                    }
                    if (line.startsWith("data:")) receivedData = true
                }
                if (!accumulator.complete) throw IncompleteStreamException()
                return@withContext accumulator.result()
            } catch (e: LlmException) {
                ensureActive()
                val retryable = e.statusCode == 429 || (e.statusCode ?: 0) >= 500
                if (!retryable || receivedData || attempt >= MAX_ATTEMPTS) throw e
                LOG.info("LiteLLM-Anfrage fehlgeschlagen (${e.statusCode}), Versuch $attempt – erneuter Versuch")
                delay(1000L * attempt * attempt)
            } catch (e: java.io.IOException) {
                // Abbruch (Stopp-Button) schließt den Stream → IOException; das ist kein Fall für den Retry
                ensureActive()
                if (receivedData || attempt >= MAX_ATTEMPTS) {
                    if (e is IdleTimeoutException || e is IncompleteStreamException) throw LlmException(e.message.orEmpty(), cause = e)
                    throw LlmException("Verbindung zu LiteLLM fehlgeschlagen: ${e.message}", cause = e)
                }
                LOG.info("LiteLLM-Verbindung fehlgeschlagen (${e.message}), Versuch $attempt – erneuter Versuch")
                delay(1000L * attempt)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val response = sendString(get("/models"))
        val obj = StreamAccumulator.json.parseToJsonElement(response).asObjectOrNull()
        val data = obj?.get("data") as? JsonArray ?: return@withContext emptyList()
        data.mapNotNull { (it as? JsonObject)?.str("id") }.distinct().sorted()
    }

    /** LiteLLM-spezifisch: /model/info liefert Kontextgrößen. Fehler werden toleriert. */
    suspend fun modelInfo(): Map<String, ModelInfo> = withContext(Dispatchers.IO) {
        val response = try {
            sendString(getRoot("/model/info"))
        } catch (e: LlmException) {
            LOG.info("model/info nicht verfügbar: ${e.message}")
            return@withContext emptyMap()
        }
        val obj = StreamAccumulator.json.parseToJsonElement(response).asObjectOrNull()
        val data = obj?.get("data") as? JsonArray ?: return@withContext emptyMap()
        val result = LinkedHashMap<String, ModelInfo>()
        for (entry in data) {
            val e = entry as? JsonObject ?: continue
            val name = e.str("model_name") ?: continue
            val info = e["model_info"] as? JsonObject
            val underlying = (e["litellm_params"] as? JsonObject)?.str("model")
            val existing = result[name]
            val parsed = ModelInfo(
                name = name,
                maxInputTokens = info?.int("max_input_tokens") ?: info?.int("max_tokens"),
                maxOutputTokens = info?.int("max_output_tokens"),
                supportsFunctionCalling = info?.bool("supports_function_calling"),
                provider = info?.str("litellm_provider") ?: underlying?.substringBefore('/'),
                supportsReasoning = info?.bool("supports_reasoning"),
                reasoningEfforts = info?.let(::parseReasoningEfforts).orEmpty(),
                underlyingModel = underlying,
                supportsVision = info?.bool("supports_vision"),
                inputCostPerToken = info?.double("input_cost_per_token"),
                outputCostPerToken = info?.double("output_cost_per_token"),
            )
            if (existing == null || (existing.maxInputTokens == null && parsed.maxInputTokens != null)) result[name] = parsed
        }
        result
    }

    /** LiteLLM-spezifisch: Verbrauch und Budget des verwendeten API-Keys (ohne `key`-Parameter = eigener Key). */
    suspend fun keyInfo(): KeyQuota = withContext(Dispatchers.IO) {
        KeyQuota.parse(sendString(getRoot("/key/info")))
            ?: throw LlmException("LiteLLM liefert keine Budget-Informationen für diesen Key.")
    }

    /** Liest `supports_<stufe>_reasoning_effort`-Flags (z. B. `supports_xhigh_reasoning_effort`). */
    private fun parseReasoningEfforts(info: JsonObject): Map<ReasoningEffort, Boolean> {
        val result = LinkedHashMap<ReasoningEffort, Boolean>()
        for (key in info.keys) {
            val level = REASONING_FLAG.matchEntire(key)?.groupValues?.get(1) ?: continue
            val effort = ReasoningEffort.fromApiValue(level) ?: continue
            info.bool(key)?.let { result[effort] = it }
        }
        return result
    }

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

    // ---------------------------------------------------------------- HTTP

    private fun endpoint(path: String): URI {
        val base = connection.baseUrl.trim().trimEnd('/')
        val withV1 = if (base.endsWith("/v1")) base else "$base/v1"
        return URI.create(withV1 + path)
    }

    private fun rootEndpoint(path: String): URI {
        val base = connection.baseUrl.trim().trimEnd('/').removeSuffix("/v1")
        return URI.create(base + path)
    }

    private fun post(path: String, body: String): HttpRequest = HttpRequest.newBuilder(endpoint(path))
        .timeout(timeout)
        .header("Authorization", "Bearer ${connection.apiKey}")
        .header("Content-Type", "application/json")
        .header("Accept", "text/event-stream, application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        .build()

    private fun get(path: String): HttpRequest = HttpRequest.newBuilder(endpoint(path))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer ${connection.apiKey}")
        .GET().build()

    private fun getRoot(path: String): HttpRequest = HttpRequest.newBuilder(rootEndpoint(path))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer ${connection.apiKey}")
        .GET().build()

    private suspend fun send(request: HttpRequest): HttpResponse<InputStream> = runInterruptible {
        try {
            httpClient().send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: javax.net.ssl.SSLException) {
            throw LlmException(IdeHttp.tlsHint(e), cause = e)
        } catch (e: java.net.ConnectException) {
            throw LlmException("LiteLLM nicht erreichbar (${request.uri().host}). Proxy-Einstellungen der IDE prüfen.", cause = e)
        } catch (e: java.net.http.HttpTimeoutException) {
            throw LlmException("Zeitüberschreitung bei der Anfrage an LiteLLM.", cause = e)
        }
    }

    private suspend fun sendString(request: HttpRequest): String {
        val response = send(request)
        val text = response.body().use { it.readBytes().toString(StandardCharsets.UTF_8) }
        if (response.statusCode() !in 200..299) throw httpError(response.statusCode(), text, response.location())
        return text
    }

    /** Ziel einer Weiterleitung (Redirects werden bewusst nicht verfolgt, damit der API-Key nicht weitergereicht wird). */
    private fun HttpResponse<*>.location(): String? = headers().firstValue("Location").orElse(null)

    /**
     * Liest den Stream zeilenweise; das blockierende Lesen läuft im IO-Thread, [onLine] wird dort aufgerufen.
     * Ein Wächter schließt den Stream sofort, wenn die Coroutine abgebrochen wird (Stopp-Button) oder länger
     * als [idle] keine Zeile mehr kam – das blockierende `readLine()` endet dann mit einer IOException.
     * Bei Abbruch wird eine CancellationException geworfen, bei Leerlauf eine [IdleTimeoutException].
     */
    private suspend fun readLines(stream: InputStream, idle: Duration, onLine: (String) -> Unit): Unit = coroutineScope {
        val idleNanos = idle.toNanos().coerceAtLeast(1)
        val lastLine = AtomicLong(System.nanoTime())
        val idleExpired = AtomicBoolean(false)
        val watcher = launch {
            try {
                while (true) {
                    val remaining = idleNanos - (System.nanoTime() - lastLine.get())
                    if (remaining <= 0) {
                        idleExpired.set(true)
                        break
                    }
                    delay(TimeUnit.NANOSECONDS.toMillis(remaining) + 1)
                }
            } finally {
                // Auch bei Abbruch: Schließen beendet das blockierende Lesen sofort
                runCatching { stream.close() }
            }
        }
        try {
            runInterruptible(Dispatchers.IO) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        lastLine.set(System.nanoTime())
                        onLine(line)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            // Durch Abbruch geschlossen → CancellationException statt Verbindungsfehler
            ensureActive()
            if (idleExpired.get()) throw idleTimeout(idle)
            throw e
        } finally {
            watcher.cancel()
        }
        ensureActive()
        if (idleExpired.get()) throw idleTimeout(idle)
    }

    private fun idleTimeout(idle: Duration) =
        IdleTimeoutException("Keine Daten von LiteLLM seit ${idle.toSeconds()} s – Verbindung abgebrochen.")

    /** Leerlauf im Stream; vor dem ersten Datenpaket greift der normale Retry für Verbindungsfehler. */
    private class IdleTimeoutException(message: String) : java.io.IOException(message)

    /** Stream endete ohne Abschluss: Text und Tool-Argumente sind womöglich abgeschnitten. */
    private class IncompleteStreamException :
        java.io.IOException("Die Antwort von LiteLLM brach vorzeitig ab (Verbindung ohne Abschluss beendet).")

    private fun httpError(status: Int, body: String, location: String? = null): LlmException {
        val message = try {
            val obj = StreamAccumulator.json.parseToJsonElement(body).asObjectOrNull()
            (obj?.get("error") as? JsonObject)?.str("message") ?: obj?.str("detail") ?: body
        } catch (_: Exception) {
            body
        }.take(800)
        val hint = when (status) {
            in 300..399 -> " (Weiterleitung nach ${location ?: "unbekanntes Ziel"} – Basis-URL in den Einstellungen prüfen)"
            401, 403 -> " (API-Key prüfen)"
            404 -> " (URL oder Modellname prüfen)"
            407 -> " (Proxy-Authentifizierung in den IDE-Einstellungen prüfen)"
            429 -> " (Rate-Limit/Budget erreicht)"
            else -> ""
        }
        val detail = if (message.isBlank()) "" else ": $message"
        return LlmException("LiteLLM-Fehler $status$hint$detail", status)
    }

    companion object {
        private val LOG = logger<LiteLlmClient>()
        private const val MAX_ATTEMPTS = 3
        private val REASONING_FLAG = Regex("supports_([a-z]+)_reasoning_effort")

        /** Nur für Tests: ersetzt das Leerlauf-Timeout zwischen zwei Stream-Zeilen (Standard: Anfrage-Timeout). */
        @Volatile
        internal var idleTimeoutOverride: Duration? = null

        private fun httpClient(): HttpClient = IdeHttp.client()

        /** Client mit den gespeicherten Zugangsdaten (blockiert ggf. kurz beim ersten Laden). */
        fun fromSettings(): LiteLlmClient = LiteLlmClient(CredentialsStore.load())
    }
}
