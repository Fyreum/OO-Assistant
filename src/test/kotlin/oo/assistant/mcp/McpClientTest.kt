package oo.assistant.mcp

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * MCP-Client gegen einen lokalen Fake-Server (Streamable HTTP): Sitzung, JSON- und SSE-Antworten, Paginierung,
 * Anfragen des Servers im Stream, abgelaufene Sitzung und Fehler. Braucht die IDE (Proxy/Zertifikate über IdeHttp).
 */
class McpClientTest : BasePlatformTestCase() {
    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val rejected = CopyOnWriteArrayList<String>()
    @Volatile private var session = "s1"
    @Volatile private var expired = false

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/mcp") { handle(it) }
        server.start()
    }

    override fun tearDown() {
        try {
            server.stop(0)
        } finally {
            super.tearDown()
        }
    }

    private val url get() = "http://127.0.0.1:${server.address.port}/mcp"

    private fun client(token: String = "Bearer t") = McpClient(url, "Authorization", token, Duration.ofSeconds(10))

    fun testListsToolsAcrossJsonAndSsePagesAndRejectsServerRequests() = runBlocking {
        val tools = client().listTools()
        assertEquals(listOf("search_issues", "create_issue"), tools.map { it.name })
        assertEquals(true, tools[0].readOnly)
        assertNull(tools[1].readOnly)
        // Die Sampling-Anfrage aus dem SSE-Stream wurde mit „nicht unterstützt“ beantwortet
        assertEquals(listOf("srv-1"), rejected)
        val initialize = requests.first { it.second.contains("\"initialize\"") }
        assertTrue(initialize.first.contains("Bearer t"))
        // Nach initialize: Sitzung und Protokollversion in jedem Request
        val list = requests.last { it.second.contains("tools/list") }
        assertTrue(list.first.contains("mcp-session-id=s1"))
        assertTrue(list.first.contains("mcp-protocol-version=2025-06-18"))
    }

    fun testCallsToolAndReinitializesExpiredSession() = runBlocking {
        val client = client()
        client.listTools()
        expired = true
        session = "s2"
        val result = client.callTool("search_issues", buildJsonObject { put("query", "bug") })
        assertFalse(result.isError)
        assertEquals("found: {\"query\":\"bug\"}", result.text)
        assertEquals(2, requests.count { it.second.contains("\"initialize\"") })
        val error = client.callTool("fail", JsonObject(emptyMap()))
        assertTrue(error.isError)
        assertEquals("kaputt", error.text)
    }

    fun testReportsAuthenticationErrors() = runBlocking {
        val error = try {
            client(token = "Bearer falsch").listTools()
            null
        } catch (e: McpException) {
            e
        }
        assertEquals(401, error?.status)
        assertTrue(error!!.message!!.contains("Anmeldung abgelehnt"))
    }

    // ------------------------------------------------------------------ Fake-Server

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
        val headers = ex.requestHeaders.entries.joinToString(";") { (k, v) -> k.lowercase() + "=" + v.joinToString(",") }
        requests += headers to body
        if (ex.requestHeaders.getFirst("Authorization") != "Bearer t") return send(ex, 401, "unauthorized")
        if (ex.requestMethod == "DELETE") return send(ex, 200, "")
        val message = McpClient.parseObject(body)
        val method = (message["method"] as? JsonPrimitive)?.content
        val id = message["id"]
        if (method == null) {
            // Antwort des Clients auf unsere Anfrage im Stream
            rejected += message["id"]!!.jsonPrimitive.content
            return send(ex, 202, "")
        }
        if (method != "initialize" && ex.requestHeaders.getFirst("Mcp-Session-Id") != session) return send(ex, 404, "unknown session")
        when (method) {
            "initialize" -> {
                expired = false
                ex.responseHeaders.add("Mcp-Session-Id", session)
                json(ex, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fake","version":"1"}}}""")
            }
            "notifications/initialized" -> send(ex, 202, "")
            "tools/list" -> {
                val cursor = (message["params"]?.jsonObject?.get("cursor") as? JsonPrimitive)?.content
                if (cursor == null) {
                    sse(ex, listOf(
                        """{"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1}}""",
                        """{"jsonrpc":"2.0","id":"srv-1","method":"sampling/createMessage","params":{}}""",
                        """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"search_issues","description":"Suche","inputSchema":{"type":"object","properties":{"query":{"type":"string"}}},"annotations":{"readOnlyHint":true}}],"nextCursor":"p2"}}""",
                    ))
                } else {
                    json(ex, """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"create_issue","inputSchema":{"type":"object"}}]}}""")
                }
            }
            "tools/call" -> {
                val params = message["params"]!!.jsonObject
                val name = params["name"]!!.jsonPrimitive.content
                val result = if (name == "fail") """{"content":[{"type":"text","text":"kaputt"}],"isError":true}"""
                else """{"content":[{"type":"text","text":${JsonPrimitive("found: " + params["arguments"])}}]}"""
                sse(ex, listOf("""{"jsonrpc":"2.0","id":$id,"result":$result}"""))
            }
            else -> json(ex, """{"jsonrpc":"2.0","id":$id,"error":{"code":-32601,"message":"unknown"}}""")
        }
    }

    private fun json(ex: HttpExchange, text: String) {
        ex.responseHeaders.add("Content-Type", "application/json")
        send(ex, 200, text)
    }

    private fun sse(ex: HttpExchange, events: List<String>) {
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, 0)
        ex.responseBody.use { out ->
            out.write(": keep-alive\n\n".toByteArray())
            for (event in events) {
                out.write("event: message\ndata: $event\n\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
                // Kurze Pause: der Client beantwortet Server-Anfragen, bevor die eigentliche Antwort kommt
                Thread.sleep(50)
            }
        }
    }

    private fun send(ex: HttpExchange, status: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
    }
}
