package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.text.StringUtil
import oo.assistant.chat.AttachmentRef
import oo.assistant.chat.SnippetOrigin
import oo.assistant.chat.SpecialKind
import javax.swing.Icon

object AssistantIcons {
    val Assistant: Icon = IconLoader.getIcon("/icons/ooAssistant.svg", AssistantIcons::class.java)
}

/**
 * Chip für einen Anhang. Markierungen erscheinen wie in anderen IDE-Assistenten als
 * „Auswahl  Datei.kt 53-57“ (Datei-Icon) bzw. „OO Assistant  Chat-Titel 16-20“ (Plugin-Icon).
 */
fun attachmentChip(
    project: Project,
    ref: AttachmentRef,
    surfaceLevel: Int,
    onClick: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
): FileChip {
    val chat = ref.chat
    val special = ref.special
    val image = ref.image
    return when {
        // Bilder öffnen immer die Vorschau (weder Datei noch Zeile zum Anspringen)
        image != null -> FileChip(
            project, "", "Bild", false, surfaceLevel, { ImagePreview.show(project, image) }, onRemove,
            suffix = shorten(image.name ?: "${image.width}×${image.height}", 24),
            tooltip = tooltip(image.label, "Klicken für die Vorschau"),
            icon = AllIcons.FileTypes.Image,
        )
        special != null -> when (special.kind) {
            SpecialKind.LOCAL_CHANGES -> FileChip(
                project, "", "Lokale Änderungen", false, surfaceLevel, onClick, onRemove,
                tooltip = tooltip("Lokale Änderungen", "Nicht committeter Diff der Arbeitskopie – wird beim Senden ermittelt."),
                icon = AllIcons.Vcs.Changelist,
            )
            SpecialKind.RULE -> FileChip(
                project, "", "Regel", false, surfaceLevel, onClick, onRemove,
                suffix = shorten(special.name.orEmpty(), 24),
                tooltip = tooltip("Projektregel „${special.name}“", "Datei: .oo-assistant/rules/${special.name}.md"),
                icon = AllIcons.FileTypes.Text,
            )
        }
        chat != null && chat.origin == SnippetOrigin.CONSOLE -> FileChip(
            project, "", "Konsole", false, surfaceLevel, onClick, onRemove,
            suffix = shorten(chat.title.ifBlank { "Ausgabe" }, 24),
            tooltip = tooltip("Konsolenausgabe „${chat.title}“ (${chat.text.lines().size} Zeilen)", preview(chat.text.trim().lines().takeLast(8).joinToString("\n"))),
            icon = AllIcons.Debugger.Console,
        )
        chat != null && chat.origin == SnippetOrigin.DIFF -> FileChip(
            project, "", "Änderungen", false, surfaceLevel, onClick, onRemove,
            suffix = shorten(chat.title, 32),
            tooltip = tooltip(chat.title, preview(chat.text)),
            icon = AllIcons.Vcs.History,
        )
        chat != null && chat.origin == SnippetOrigin.CODE_BLOCK -> FileChip(
            project, "", "Codeblock", false, surfaceLevel, onClick, onRemove,
            suffix = chat.title.takeIf { it.isNotBlank() && it != "code" },
            tooltip = tooltip("Codeblock aus einer Antwort", preview(chat.text)),
            icon = AllIcons.Actions.Diff,
        )
        chat != null -> FileChip(
            project, ref.path, "OO Assistant", false, surfaceLevel, onClick, onRemove,
            suffix = listOfNotNull(shorten(chat.title.ifBlank { "Chat" }), ref.lineRange).joinToString(" "),
            tooltip = tooltip("Markierung im Chat „${chat.title}“" + (ref.lineRange?.let { ", Zeilen $it" } ?: ""), preview(chat.text)),
            icon = AssistantIcons.Assistant,
        )
        ref.selection && ref.startLine != null -> FileChip(
            project, ref.path, "Auswahl", false, surfaceLevel, onClick, onRemove,
            suffix = listOfNotNull(shorten(ref.path.substringAfterLast('/')), ref.lineRange).joinToString(" "),
            tooltip = tooltip("Markierung in ${ref.path}, Zeilen ${ref.lineRange}", null),
        )
        else -> FileChip(
            project, ref.path, ref.label, ref.isDirectory, surfaceLevel, onClick, onRemove,
            icon = if (ref.isDirectory && (ref.path == "." || ref.path.isEmpty())) AllIcons.Actions.ProjectDirectory else null,
        )
    }
}

/** Kürzt lange Datei- bzw. Chat-Namen im Chip (vollständig im Tooltip). */
private fun shorten(text: String, max: Int = 16): String =
    if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

/** Tooltip mit Überschrift und optionalem Vorschautext – alle Fremdtexte escaped. */
private fun tooltip(title: String, body: String?): String = buildString {
    append("<html><b>").append(StringUtil.escapeXmlEntities(title)).append("</b>")
    if (!body.isNullOrBlank()) {
        append("<br><pre style=\"margin-top:4px\">").append(StringUtil.escapeXmlEntities(body)).append("</pre>")
    }
    append("</html>")
}

private fun preview(text: String): String {
    val lines = text.trim().lines()
    val head = lines.take(8).joinToString("\n") { if (it.length > 120) it.take(119) + "…" else it }
    return if (lines.size > 8) "$head\n…" else head
}
