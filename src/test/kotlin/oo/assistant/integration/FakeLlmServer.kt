package oo.assistant.integration

import com.intellij.testFramework.PsiTestUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import oo.assistant.llm.StreamAccumulator
import oo.assistant.settings.LiteLlmConnection
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fake-LiteLLM: beantwortet jede Chat-Anfrage mit den SSE-Datenzeilen aus [answer] (Index der Anfrage, Body).
 * `[DONE]` gehört nicht automatisch dazu – so lassen sich auch abgebrochene Streams nachstellen.
 */
class FakeLlmServer(private val answer: (Int, JsonObject) -> List<String>) : AutoCloseable {
    val requests = CopyOnWriteArrayList<JsonObject>()
    /** Antwort auf `GET /v1/models`. */
    @Volatile
    var models: List<String> = emptyList()

    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@FakeLlmServer.executor
        createContext("/v1/chat/completions") { exchange ->
            exchange.handle {
                val body = StreamAccumulator.json.parseToJsonElement(requestBody.use { it.readBytes() }.toString(StandardCharsets.UTF_8)).jsonObject
                val index = synchronized(requests) { requests += body; requests.lastIndex }
                val lines = answer(index, body)
                responseHeaders.add("Content-Type", "text/event-stream")
                sendResponseHeaders(200, 0)
                responseBody.use { out -> lines.forEach { out.write("data: $it\n\n".toByteArray(StandardCharsets.UTF_8)) } }
            }
        }
        createContext("/v1/models") { exchange ->
            exchange.handle {
                val bytes = buildJsonObject {
                    putJsonArray("data") { models.forEach { addJsonObject { put("id", it) } } }
                }.toString().toByteArray(StandardCharsets.UTF_8)
                sendResponseHeaders(200, bytes.size.toLong())
                responseBody.use { it.write(bytes) }
            }
        }
        start()
    }

    val connection = LiteLlmConnection("http://127.0.0.1:${server.address.port}", "test-key")

    private fun HttpExchange.handle(block: HttpExchange.() -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // Client hat die Verbindung geschlossen oder der Server wird gestoppt
        } finally {
            runCatching { close() }
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }

    companion object {
        const val DONE = "[DONE]"

        fun text(text: String): String = chunk { put("content", text) }

        /** Vollständige Textantwort. */
        fun answer(text: String, finish: String = "stop"): List<String> = listOf(text(text), finish(finish), DONE)

        fun toolCall(index: Int, id: String, name: String, arguments: String): String = chunk {
            putJsonArray("tool_calls") {
                addJsonObject {
                    put("index", index)
                    put("id", id)
                    put("type", "function")
                    putJsonObject("function") { put("name", name); put("arguments", arguments) }
                }
            }
        }

        fun finish(reason: String): String = buildJsonObject {
            putJsonArray("choices") {
                addJsonObject { put("index", 0); putJsonObject("delta") {}; put("finish_reason", reason) }
            }
        }.toString()

        private fun chunk(delta: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String = buildJsonObject {
            putJsonArray("choices") { addJsonObject { put("index", 0); putJsonObject("delta", delta) } }
        }.toString()

        fun messages(request: JsonObject): List<JsonObject> = request["messages"]!!.jsonArray.map { it.jsonObject }
    }
}
