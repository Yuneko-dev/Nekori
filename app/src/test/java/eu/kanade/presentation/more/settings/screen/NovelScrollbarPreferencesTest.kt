package eu.kanade.presentation.more.settings.screen

import eu.kanade.presentation.reader.settings.novelScrollbarMode
import eu.kanade.presentation.reader.settings.setNovelScrollbarMode
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class NovelScrollbarPreferencesTest {

    @Test
    fun `hide flag is an optional Boolean with false default and shared persisted key`() {
        val store = InMemoryPreferenceStore()
        val preferences = ReaderPreferences(store)
        val hide = preferences.novelHideWebViewScrollbar

        assertEquals("pref_novel_hide_webview_scrollbar", hide.key())
        assertFalse(hide.defaultValue())
        assertFalse(hide.get())
        assertFalse(hide.isSet())
        hide.set(true)
        assertEquals(true, store.getAll()[hide.key()])
        assertTrue(ReaderPreferences(store).novelHideWebViewScrollbar.get())
        assertTrue(preferences.novelShowProgressSlider.get())
        assertFalse(preferences.novelVerticalScrollbar.get())
        assertEquals("right", preferences.novelVerticalScrollbarPosition.get())
        assertEquals("half", preferences.novelVerticalProgressSliderSize.get())
    }

    @Test
    fun `additional screen reset clears hide even when mode none hides the row and preserves authored content`() {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
            setNovelScrollbarMode("none")
            novelHideWebViewScrollbar.set(true)
            novelAutoLoadNextChapterAt.set(0)
        }
        val authored = listOf(
            preferences.novelCustomCss to "/* user CSS */\nbody { color: red; }",
            preferences.novelCustomJs to "/* user JS */\nwindow.userValue = 1;",
            preferences.novelCustomCssSnippets to "[{\"id\":\"css\",\"code\":\"p { color: red; }\"}]",
            preferences.novelCustomJsSnippets to "[{\"id\":\"js\",\"code\":\"window.userValue = 2;\"}]",
            preferences.novelRegexReplacements to "[{\"pattern\":\"a\",\"replacement\":\"b\"}]",
        )
        authored.forEach { (preference, value) -> preference.set(value) }

        val reset = SettingsNovelReaderScreen.additionalResetPreferences(preferences)

        assertTrue(reset.any { it.key() == preferences.novelHideWebViewScrollbar.key() })
        assertEquals(0, preferences.novelAutoLoadNextChapterAt.get()) // Reading the reset list does not normalize 0.
        assertEquals(
            "none",
            novelScrollbarMode(
                preferences.novelShowProgressSlider.get(),
                preferences.novelVerticalScrollbar.get(),
                preferences.novelVerticalScrollbarPosition.get(),
            ),
        )
        reset.forEach { it.delete() }

        assertFalse(preferences.novelHideWebViewScrollbar.get())
        assertFalse(preferences.novelHideWebViewScrollbar.isSet())
        assertTrue(preferences.novelShowProgressSlider.get())
        authored.forEach { (preference, value) -> assertEquals(value, preference.get()) }
    }
}
