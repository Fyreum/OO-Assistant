package oo.assistant.integration

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import oo.assistant.llm.LlmException
import oo.assistant.llm.ModelCatalog
import oo.assistant.llm.UtilityRequest
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.CredentialsStore
import oo.assistant.settings.LiteLlmConnection

/** Modellkatalog: Cache nur für die Verbindung, von der er geladen wurde. */
class ModelCatalogTest : BasePlatformTestCase() {
    private val first = FakeLlmServer { _, _ -> emptyList() }.apply { models = listOf("alt-a", "alt-b") }
    private val second = FakeLlmServer { _, _ -> emptyList() }.apply { models = listOf("neu") }

    override fun runInDispatchThread(): Boolean = false

    override fun tearDown() {
        try {
            CredentialsStore.save(LiteLlmConnection("", ""))
            // Leert den Katalog für nachfolgende Tests
            runBlocking { runCatching { ModelCatalog.get().refresh() } }
            first.close()
            second.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testChangedConnectionReloadsModels() = runBlocking {
        val catalog = ModelCatalog.get()
        CredentialsStore.save(first.connection)
        assertEquals(listOf("alt-a", "alt-b"), catalog.refresh())
        // Gleiche Verbindung: aus dem Cache
        first.models = listOf("alt-c")
        assertEquals(listOf("alt-a", "alt-b"), catalog.refresh())
        CredentialsStore.save(second.connection)
        assertEquals(listOf("neu"), catalog.refresh())

        // Neue Verbindung nicht erreichbar: keine Modelle des alten Proxys mehr anbieten
        CredentialsStore.save(LiteLlmConnection("http://127.0.0.1:1", "key"))
        try {
            catalog.refresh()
            fail("LlmException erwartet")
        } catch (_: LlmException) {
        }
        assertTrue(catalog.models.isEmpty())
    }

    fun testUtilityRequestsLeaveRoomForReasoning() {
        val gpt = UtilityRequest.body("gpt-5.1", "s", "u", maxTokens = 4_000, reasoning = false)
        assertEquals("none", gpt["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals(4_000, gpt["max_tokens"]!!.jsonPrimitive.int)
        // Nur senden, wenn das Modell die Stufe kennt
        assertNull(UtilityRequest.body("claude-sonnet-5-6", "s", "u", 4_000, reasoning = false)["reasoning_effort"])
        assertNull(UtilityRequest.body("gpt-5.1", "s", "u", 4_000)["reasoning_effort"])
        val limit = AssistantSettings.get().maxOutputTokens
        assertEquals(limit, UtilityRequest.body("gpt-5.1", "s", "u", limit + 1)["max_tokens"]!!.jsonPrimitive.int)
    }
}
