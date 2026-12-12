package oo.assistant.llm

import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import java.net.http.HttpClient
import java.time.Duration
import javax.net.ssl.SSLContext

/**
 * Gemeinsamer HTTP-Client für LiteLLM und MCP-Server: Proxy- und Proxy-Auth-Einstellungen der IDE sowie deren
 * Zertifikatsspeicher (Einstellungen › Tools › Server Certificates). Selbst signierte bzw. von einer Firmen-CA
 * ausgestellte Zertifikate funktionieren, sobald sie dort hinterlegt oder beim ersten Zugriff bestätigt wurden.
 * Weiterleitungen werden nie verfolgt, damit Zugangsdaten nicht an ein fremdes Ziel gehen.
 */
object IdeHttp {
    @Volatile
    private var client: HttpClient? = null

    @Volatile
    private var clientSsl: SSLContext? = null

    fun client(): HttpClient {
        // Neuer Client, wenn die IDE ihren SSL-Kontext austauscht (z. B. nach Änderung der Zertifikate)
        val ssl = CertificateManager.getInstance().sslContext
        client?.let { if (clientSsl === ssl) return it }
        synchronized(this) {
            client?.let { if (clientSsl === ssl) return it }
            val proxy = JdkProxyProvider.getInstance()
            val created = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .proxy(proxy.proxySelector)
                .authenticator(proxy.authenticator)
                .sslContext(ssl)
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
            client = created
            clientSsl = ssl
            return created
        }
    }

    /** Verständliche Meldung für typische TLS-Fehler (unbekanntes bzw. selbst signiertes Zertifikat). */
    fun tlsHint(e: javax.net.ssl.SSLException): String = when {
        e.message.orEmpty().contains("No subject alternative", ignoreCase = true) ||
            e.message.orEmpty().contains("No name matching", ignoreCase = true) ->
            "TLS-Fehler: Das Zertifikat passt nicht zum Hostnamen der URL (Subject Alternative Name prüfen). (${e.message})"
        else ->
            "TLS-Fehler: Das Zertifikat des Servers wird nicht vertraut. Selbst signiertes Zertifikat bzw. Firmen-CA unter " +
                "Einstellungen › Tools › Server Certificates hinzufügen. (${e.message})"
    }
}
