package oo.assistant.llm

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import oo.assistant.settings.AssistantSettings
import oo.assistant.settings.CredentialsStore
import oo.assistant.settings.LiteLlmConnection

/** Modelle und Kontextgrößen vom LiteLLM-Proxy (gecacht). */
@Service(Service.Level.APP)
class ModelCatalog {
    private val mutex = Mutex()

    @Volatile
    var models: List<String> = emptyList()
        private set

    @Volatile
    private var info: Map<String, ModelInfo> = emptyMap()

    @Volatile
    private var loadedAt: Long = 0

    /** Verbindung, von der [models] und [info] stammen. */
    @Volatile
    private var loadedFor: LiteLlmConnection? = null

    suspend fun refresh(force: Boolean = false): List<String> = mutex.withLock {
        val connection = CredentialsStore.load()
        if (connection != loadedFor) {
            // Anderer Proxy oder Key: Modelle und Limits der alten Verbindung gelten nicht mehr – auch nicht, wenn das Laden scheitert
            models = emptyList()
            info = emptyMap()
            loadedFor = null
        } else if (!force && models.isNotEmpty() && System.currentTimeMillis() - loadedAt < 10 * 60_000) {
            return models
        }
        val client = LiteLlmClient(connection)
        models = client.listModels()
        loadedFor = connection
        info = try {
            client.modelInfo()
        } catch (e: Exception) {
            LOG.info("Modellinfos nicht verfügbar", e)
            emptyMap()
        }
        loadedAt = System.currentTimeMillis()
        models
    }

    fun info(model: String): ModelInfo? = info[model]

    fun maxInputTokens(model: String): Int =
        info[model]?.maxInputTokens?.takeIf { it > 0 } ?: AssistantSettings.get().defaultContextTokens

    /** Eingestelltes Ausgabelimit, begrenzt auf das Maximum des Modells (manche Provider lehnen höhere Werte ab). */
    fun maxOutputTokens(model: String): Int {
        val configured = AssistantSettings.get().maxOutputTokens
        val modelMax = info[model]?.maxOutputTokens?.takeIf { it > 0 } ?: return configured
        return minOf(configured, modelMax)
    }

    companion object {
        private val LOG = logger<ModelCatalog>()
        fun get(): ModelCatalog = service()
    }
}
