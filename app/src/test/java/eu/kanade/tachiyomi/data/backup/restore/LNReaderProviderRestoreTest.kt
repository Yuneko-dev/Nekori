package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences

class LNReaderProviderRestoreTest {
    private val preferences = TranslationPreferences(InMemoryPreferenceStore())
    private val ai = AiSettingsStore(preferences, Json)
    private val restorer = LNReaderSettingsRestorer(
        json = Json,
        uiPreferences = mockk(),
        libraryPreferences = mockk(),
        readerPreferences = mockk(),
        translationPreferences = preferences,
        networkPreferences = mockk(),
        aiSettingsStore = ai,
    )

    private val settings = Json.parseToJsonElement(
        """
        {
            "AI_PROVIDERS": [
                {"id":"ok","alias":"Imported","provider":"openai","model":"test"},
                {"id":"unsupported","alias":"Unknown","provider":"unknown","model":"test"}
            ],
            "ACTIVE_AI_PROVIDER":"ok"
        }
        """.trimIndent(),
    ).jsonObject

    @Test
    fun `provider and both task choices restore independently of key consent`() {
        val keys = mapOf("ok" to "incoming", "unsupported" to "ignored")
        preferences.aiProviderApiKey("ok").set("local")

        val result = restorer.restore(settings, keys, restoreApiKeys = false)

        assertEquals(setOf("ok"), result.providerIds)
        assertEquals("Imported", ai.providers().single().alias)
        assertEquals("ok", preferences.translationProviderId().get())
        assertEquals("ok", preferences.chapterSummaryProviderId().get())
        assertEquals("local", ai.apiKey("ok"))

        restorer.restore(settings, keys, restoreApiKeys = true)
        assertEquals("incoming", ai.apiKey("ok"))
        assertEquals("", ai.apiKey("unsupported"))
    }

    @Test
    fun `blank incoming key preserves the saved credential even with consent`() {
        preferences.aiProviderApiKey("ok").set("local")

        restorer.restore(settings, mapOf("ok" to "  "), restoreApiKeys = true)

        assertEquals("ok", ai.providers().single().id)
        assertEquals("local", ai.apiKey("ok"))
    }
}
