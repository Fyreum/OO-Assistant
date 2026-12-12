package oo.assistant.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import oo.assistant.tools.ToolAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class McpUnitTest {
    private val server = McpServerConfig(id = "id-1", name = "Jira Intern", url = "https://mcp.intern/mcp")

    @Test
    fun `tool names are api safe, unique and deterministic`() {
        assertEquals("mcp__jira_intern__search.issues".replace('.', '_'), McpNames.toolName(server, "search.issues"))
        val long = McpNames.toolName(server, "a".repeat(100))
        assertEquals(64, long.length)
        assertEquals(long, McpNames.toolName(server, "a".repeat(100)))
        assertTrue(Regex("^[a-zA-Z0-9_-]{1,64}$").matches(long))
        assertTrue(long != McpNames.toolName(server, "a".repeat(99) + "b"))
    }

    @Test
    fun `access follows annotations or server setting`() {
        val readOnly = McpTool("search", null, "", JsonObject(emptyMap()), readOnly = true)
        val unknown = McpTool("create", null, "", JsonObject(emptyMap()), readOnly = null)
        assertEquals(ToolAccess.READ, McpAgentTool(server, readOnly).access)
        assertEquals(ToolAccess.WRITE, McpAgentTool(server, unknown).access)
        assertEquals(ToolAccess.READ, McpAgentTool(server.copy(access = McpAccess.READ), unknown).access)
        assertEquals(ToolAccess.WRITE, McpAgentTool(server.copy(access = McpAccess.WRITE), readOnly).access)
        assertTrue(McpAgentTool(server, readOnly).description.startsWith("[MCP server \"Jira Intern\", tool search] "))
    }

    @Test
    fun `schemas are normalized to objects with properties`() {
        val schema = McpClient.parseObject("""{"${'$'}schema":"x","required":["a"]}""")
        val normalized = McpSchemas.normalize(schema)
        assertFalse(normalized.containsKey("\$schema"))
        assertEquals(JsonPrimitive("object"), normalized["type"])
        assertEquals(JsonObject(emptyMap()), normalized["properties"])
        assertTrue(normalized.containsKey("required"))
    }

    @Test
    fun `call results become text`() {
        val result = McpClient.toCallResult(McpClient.parseObject("""
            {"content":[{"type":"text","text":"A"},{"type":"image","mimeType":"image/png","data":"x"},
             {"type":"resource","resource":{"uri":"u","text":"R"}},{"type":"resource_link","name":"n","uri":"https://x"}]}
        """))
        assertEquals("A\n\n[image (image/png) – nicht übernommen]\n\nR\n\n[Link: n https://x]", result.text)
        assertFalse(result.isError)
        val structured = McpClient.toCallResult(McpClient.parseObject("""{"content":[],"structuredContent":{"k":1},"isError":true}"""))
        assertEquals("{\"k\":1}", structured.text)
        assertTrue(structured.isError)
    }

    @Test
    fun `sse reader joins data lines and stops on request`() {
        val events = mutableListOf<String>()
        SseReader(BufferedReader(StringReader(": ping\n\nevent: message\ndata: {\"a\":\ndata: 1}\n\ndata: second\n\ndata: third\n\n")))
            .forEachEvent { events += it; events.size < 2 }
        assertEquals(listOf("{\"a\":\n1}", "second"), events)
    }

    @Test
    fun `only http urls with host are accepted`() {
        org.junit.Assert.assertThrows(McpException::class.java) { McpClient.parseUrl("file:///etc/passwd") }
        org.junit.Assert.assertThrows(McpException::class.java) { McpClient.parseUrl("jira.intern") }
        assertEquals("mcp.intern", McpClient.parseUrl(" https://mcp.intern/mcp ").host)
    }

    @Test
    fun `tools without name are skipped`() {
        assertEquals(null, McpClient.parseTool(McpClient.parseObject("""{"description":"x"}""")))
        val tool = McpClient.parseTool(McpClient.parseObject("""{"name":"t","annotations":{"readOnlyHint":false,"title":"T"}}"""))!!
        assertEquals(false, tool.readOnly)
        assertEquals("T", tool.title)
        assertEquals(JsonObject(emptyMap()), tool.inputSchema)
        assertTrue(McpClient.parseObject("{}").jsonObject.isEmpty())
    }
}
