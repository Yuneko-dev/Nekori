package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.model.TranslationEngineId
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.service.TranslationPreferences

class LNReaderSettingsImportTest {
    private val store = InMemoryPreferenceStore()
    private val translation = TranslationPreferences(store)
    private val reader = ReaderPreferences(store)
    private val ai = AiSettingsStore(translation, Json)
    private val restorer = LNReaderSettingsRestorer(Json, mockk(), mockk(), reader, translation, mockk(), ai)

    @Test
    fun `reader colors and padding are converted while invalid replacements preserve them`() {
        restore("""{"CHAPTER_READER_SETTINGS":{"textColor":"#112233","theme":"#10203040","padding":0}}""")
        restore("""{"CHAPTER_READER_SETTINGS":{"textColor":"#xyz","theme":"nothex","padding":-1}}""")

        assertEquals(0xff112233.toInt(), reader.novelFontColor.get())
        assertEquals(0x40102030, reader.novelBackgroundColor.get())
        assertEquals("custom", reader.novelTheme.get())
        assertEquals(10, reader.novelMarginTop.get())
        assertEquals(0, reader.novelMarginBottom.get())
        assertEquals(0, reader.novelMarginLeft.get())
        assertEquals(0, reader.novelMarginRight.get())
    }

    @Test
    fun `chapter translation import preserves metadata engine and converts attempts to retries`() {
        translation.engineId(TranslationPurpose.METADATA).set(TranslationEngineId.GOOGLE_FREE.key)
        restore(
            """{"TRANSLATE_SETTINGS":{"engine":"llm","llmDisableStructuredOutput":true,"llmRetryMaxAttempts":3}}""",
        )

        assertEquals(TranslationEngineId.LLM.key, translation.engineId(TranslationPurpose.CHAPTER).get())
        assertEquals(TranslationEngineId.GOOGLE_FREE.key, translation.engineId(TranslationPurpose.METADATA).get())
        assertEquals(false, translation.structuredOutput().get())
        assertEquals(2, translation.requestRetryCount().get())
        restore("""{"TRANSLATE_SETTINGS":{"llmRetryMaxAttempts":99}}""")
        assertEquals(5, translation.requestRetryCount().get())
        restore("""{"TRANSLATE_SETTINGS":{"llmRetryEnabled":false,"llmRetryMaxAttempts":3}}""")
        assertEquals(0, translation.requestRetryCount().get())
    }

    @Test
    fun `only supported imported providers receive consented nonblank keys`() {
        val raw = """
            {
              "AI_PROVIDERS":[
                {"id":"ok","alias":"Primary","provider":"openai","model":"example"},
                {"id":"skip","alias":"Unknown","provider":"unsupported","model":"example"},
                {"id":"incomplete"}
              ],
              "ACTIVE_AI_PROVIDER":"ok"
            }
        """.trimIndent()
        val keys = mapOf("ok" to "fixture", "skip" to "unused", "incomplete" to "unused")
        translation.aiProviderApiKey("ok").set("previous")
        assertEquals(setOf("ok"), restore(raw, keys).providerIds)
        assertEquals("previous", ai.apiKey("ok"))
        assertEquals("ok", translation.translationProviderId().get())
        assertEquals("ok", translation.chapterSummaryProviderId().get())

        restore(raw, keys, true)
        restore(raw, mapOf("ok" to "   "), true)
        assertEquals("fixture", ai.apiKey("ok"))
        assertEquals("", ai.apiKey("skip"))
        assertEquals("", ai.apiKey("incomplete"))
    }

    private fun restore(raw: String, keys: Map<String, String> = emptyMap(), includeKeys: Boolean = false) =
        restorer.restore(Json.parseToJsonElement(raw).jsonObject, keys, includeKeys)
}
