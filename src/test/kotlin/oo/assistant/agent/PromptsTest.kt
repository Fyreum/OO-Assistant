package oo.assistant.agent

import oo.assistant.settings.AssistantSettingsState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {

    @Test
    fun `commit message prompt omits empty language and convention`() {
        val prompt = Prompts.commitMessage("  ", "", null)
        assertFalse(prompt, prompt.contains("Language"))
        assertFalse(prompt, prompt.contains("Convention"))
    }

    @Test
    fun `multiline convention gets its own block`() {
        val prompt = Prompts.commitMessage("Deutsch", "  Conventional Commits\n- Betreff max. 72 Zeichen  \n", null)
        assertTrue(prompt, prompt.contains("Language: Deutsch.\n"))
        assertTrue(prompt, prompt.contains("Convention:\nConventional Commits\n- Betreff max. 72 Zeichen\n\n"))
    }

    @Test
    fun `branch is passed for ticket ids`() {
        val prompt = Prompts.commitMessage("Deutsch", AssistantSettingsState.DEFAULT_COMMIT_CONVENTION, null, "feature/OOEC-123456-mobile-filter")
        assertTrue(prompt, prompt.contains("Current branch: feature/OOEC-123456-mobile-filter"))
        assertTrue(prompt, prompt.contains("[AssortmentController] Zeige Sortimentsfilter auch im mobilen an (OOEC-123456)"))
        assertFalse(Prompts.commitMessage("Deutsch", "x", null, " ").contains("Current branch"))
    }
}
