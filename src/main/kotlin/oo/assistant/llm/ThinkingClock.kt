package oo.assistant.llm

/** Was gerade im Stream passiert (ohne Inhalt) – für Dauer und Anzeige des Nachdenkens. */
enum class StreamActivity {
    /** Anfrage (bzw. ein erneuter Versuch) wird gesendet. */
    REQUEST,
    /** Datenpaket ohne Inhalt, z. B. Beginn der Nachricht oder Verbrauch. */
    CHUNK,
    /** Gedankengang: Text, Signatur oder verschlüsselter Block. */
    THINKING,
    TEXT,
    TOOL_CALL,
}

/** Stand des Nachdenkens einer laufenden Antwort. */
enum class ThinkingPhase {
    /** Kein Gedankengang (und keiner mehr zu erwarten). */
    NONE,
    /** Das Modell denkt nach; Text oder Tool-Aufruf haben noch nicht begonnen. */
    RUNNING,
    /** Das Modell hat nachgedacht und schreibt inzwischen die Antwort. */
    DONE,
}

/**
 * Misst, wie lange das Modell nachdenkt – ohne Wiederholungsversuche und ohne die Zeit, in der es Text oder
 * Tool-Aufrufe schreibt. Beginn ist das erste Datenpaket. Enthält dieses schon Gedankengang, lief das Nachdenken
 * bereits davor (manche Modelle senden die Zusammenfassung erst am Ende eines Blocks) – dann zählt ab dem Senden.
 */
class ThinkingClock(private val now: () -> Long = System::nanoTime) {
    /** Frühester Beginn des nächsten Gedankenabschnitts. */
    private var mark = now()
    private var receiving = false
    private var segmentStart: Long? = null
    private var segmentEnd = 0L
    private var closedNanos = 0L
    private var thought = false
    private var answering = false

    val elapsedMs: Long get() = (closedNanos + openNanos()) / 1_000_000

    fun on(activity: StreamActivity) {
        val time = now()
        when (activity) {
            StreamActivity.REQUEST -> {
                mark = time
                receiving = false
                return
            }
            StreamActivity.CHUNK -> if (!receiving) mark = time
            StreamActivity.THINKING -> {
                thought = true
                if (segmentStart == null) segmentStart = mark
                segmentEnd = time
            }
            StreamActivity.TEXT, StreamActivity.TOOL_CALL -> {
                answering = true
                closedNanos += openNanos()
                segmentStart = null
                mark = time
            }
        }
        receiving = true
    }

    /** [expected]: Das Modell denkt voraussichtlich nach, auch wenn noch nichts davon angekommen ist. */
    fun phase(expected: Boolean): ThinkingPhase = when {
        !answering && (thought || expected) -> ThinkingPhase.RUNNING
        thought -> ThinkingPhase.DONE
        else -> ThinkingPhase.NONE
    }

    private fun openNanos(): Long = segmentStart?.let { segmentEnd - it } ?: 0L
}
