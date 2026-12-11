package oo.assistant.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager

data class LiteLlmConnection(val baseUrl: String, val apiKey: String) {
    val isComplete: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()
}

/**
 * LiteLLM-URL und API-Key liegen gemeinsam im Passwortspeicher der IDE
 * (user = URL, password = Key). Nie in XML-Settings oder Logs.
 */
object CredentialsStore {
    private val attributes = CredentialAttributes(generateServiceName("OO-Assistant", "litellm"))

    @Volatile
    private var cached: LiteLlmConnection? = null

    /** Darf nicht auf dem EDT ohne Fortschrittsanzeige aufgerufen werden (PasswordSafe kann blockieren). */
    fun load(): LiteLlmConnection {
        cached?.let { return it }
        val creds = PasswordSafe.instance.get(attributes)
        val connection = LiteLlmConnection(creds?.userName.orEmpty(), creds?.getPasswordAsString().orEmpty())
        cached = connection
        return connection
    }

    /** Lädt vom EDT aus mit modaler Fortschrittsanzeige. */
    fun loadFromEdt(): LiteLlmConnection {
        cached?.let { return it }
        if (!ApplicationManager.getApplication().isDispatchThread) return load()
        return ProgressManager.getInstance().runProcessWithProgressSynchronously<LiteLlmConnection, RuntimeException>(
            { load() }, "Lade Zugangsdaten…", false, null,
        )
    }

    fun cachedOrNull(): LiteLlmConnection? = cached

    fun save(connection: LiteLlmConnection) {
        cached = connection
        val credentials = if (connection.baseUrl.isBlank() && connection.apiKey.isBlank()) null
        else Credentials(connection.baseUrl.trim(), connection.apiKey.trim())
        ApplicationManager.getApplication().executeOnPooledThread {
            PasswordSafe.instance.set(attributes, credentials)
        }
    }
}
