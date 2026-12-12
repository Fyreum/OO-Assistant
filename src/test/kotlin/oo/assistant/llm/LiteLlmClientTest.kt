package oo.assistant.llm

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import oo.assistant.settings.LiteLlmConnection
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Netzwerkverhalten des Clients gegen einen lokalen HTTP-Server: Abbruch, Leerlauf-Timeout, Weiterleitungen. */
class LiteLlmClientTest : BasePlatformTestCase() {

    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    /** Gibt hängende Stream-Antworten des Servers frei (tearDown). */
    private val release = CountDownLatch(1)
    private val targetHits = AtomicInteger()

    /** Der Client läuft in Coroutines auf Hintergrund-Threads – Test darf den EDT nicht blockieren. */
    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        executor = Executors.newCachedThreadPool()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/v1/chat/completions") { exchange -> streamOneLineThenHang(exchange) }
        server.createContext("/redirect") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val rest = exchange.requestURI.path.removePrefix("/redirect")
            exchange.responseHeaders.add("Location", "${baseUrl()}/target$rest")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            targetHits.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            val bytes = "{}".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    override fun tearDown() {
        try {
            LiteLlmClient.idleTimeoutOverride = null
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testCancellationStopsHangingStreamImmediately() = runBlocking {
        val client = LiteLlmClient(LiteLlmConnection(baseUrl(), "test-key"))
        val firstDelta = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<Throwable?>()
        // Eigener Scope: hängt der Abbruch, soll der Test scheitern statt runBlocking zu blockieren
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = scope.launch {
                try {
                    client.streamChat(body()) { firstDelta.complete(Unit) }
                    outcome.complete(null)
                } catch (t: Throwable) {
                    outcome.complete(t)
                    throw t
                }
            }
            withTimeout(10_000) { firstDelta.await() }
            val started = System.nanoTime()
            job.cancel()
            withTimeout(2_000) { job.join() }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            val error = outcome.await()
            assertTrue("CancellationException erwartet, war: $error", error is CancellationException)
            assertTrue("Abbruch dauerte $elapsedMs ms", elapsedMs < 2_000)
        } finally {
            scope.cancel()
        }
    }

    fun testIdleTimeoutAbortsStalledStream() = runBlocking {
        LiteLlmClient.idleTimeoutOverride = Duration.ofSeconds(1)
        val client = LiteLlmClient(LiteLlmConnection(baseUrl(), "test-key"))
        val error = expectLlmException { client.streamChat(body()) }
        assertTrue(error.message, error.message.orEmpty().contains("Keine Daten von LiteLLM seit 1 s"))
        assertNull(error.statusCode)
    }

    fun testRedirectIsNotFollowed() = runBlocking {
        val client = LiteLlmClient(LiteLlmConnection("${baseUrl()}/redirect", "test-key"))

        val streamError = expectLlmException { client.streamChat(body()) }
        assertEquals(302, streamError.statusCode)
        assertTrue(streamError.message, streamError.message.orEmpty().contains("Weiterleitung nach ${baseUrl()}/target/v1/chat/completions"))
        assertTrue(streamError.message, streamError.message.orEmpty().contains("Basis-URL"))

        val modelsError = expectLlmException { client.listModels() }
        assertEquals(302, modelsError.statusCode)
        assertTrue(modelsError.message, modelsError.message.orEmpty().contains("Weiterleitung nach ${baseUrl()}/target/v1/models"))

        assertEquals(0, targetHits.get())
    }

    // ---------------------------------------------------------------- Hilfen

    private fun baseUrl(): String = "http://127.0.0.1:${server.address.port}"

    private fun body(): JsonObject = buildJsonObject { put("model", "test-model") }

    private suspend fun expectLlmException(block: suspend () -> Any?): LlmException {
        try {
            withTimeout(15_000) { block() }
        } catch (e: LlmException) {
            return e
        }
        throw AssertionError("LlmException erwartet")
    }

    /** Sendet Header und eine SSE-Zeile und hängt dann (wie ein stehengebliebener Proxy). */
    private fun streamOneLineThenHang(exchange: HttpExchange) {
        try {
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hal\"}}]}\n\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            release.await(60, TimeUnit.SECONDS)
        } catch (_: Exception) {
            // Client hat die Verbindung geschlossen oder Server wird gestoppt
        } finally {
            runCatching { exchange.close() }
        }
    }
}
