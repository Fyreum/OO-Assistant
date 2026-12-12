package oo.assistant.chat

/**
 * Kontext-Verweise im Nachrichtentext (wie beim JetBrains AI Assistant):
 * - `#localChanges` – nicht committeter Diff der Arbeitskopie
 * - `#rule:name` – Projektregel aus `.oo-assistant/rules/name.md`
 *
 * Die Verweise bleiben im Text stehen und werden zusätzlich als Anhang mitgesendet.
 */
object ContextTokens {
    private val LOCAL_CHANGES = Regex("""(?<![\w#/])#localChanges\b""", RegexOption.IGNORE_CASE)
    private val RULE = Regex("""(?<![\w#/])#rule:([A-Za-z0-9][A-Za-z0-9._-]{0,63})""", RegexOption.IGNORE_CASE)

    fun attachments(text: String): List<AttachmentRef> = buildList {
        if (LOCAL_CHANGES.containsMatchIn(text)) add(AttachmentRef("", special = SpecialContext(SpecialKind.LOCAL_CHANGES)))
        RULE.findAll(text).map { it.groupValues[1].removeSuffix(".md").removeSuffix(".") }.distinctBy { it.lowercase() }.forEach {
            add(AttachmentRef("", special = SpecialContext(SpecialKind.RULE, it)))
        }
    }

    /** Fasst Anhänge zusammen; bei gleichem Ziel ([AttachmentRef.sameTarget]) gewinnt der erste. */
    fun merge(vararg lists: List<AttachmentRef>): List<AttachmentRef> {
        val result = mutableListOf<AttachmentRef>()
        for (ref in lists.asList().flatten()) if (result.none { it.sameTarget(ref) }) result += ref
        return result
    }
}
