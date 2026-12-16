package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.content.Context
import android.view.View
import android.webkit.WebView
import eu.kanade.presentation.reader.settings.novelScrollbarMode
import eu.kanade.presentation.reader.settings.setNovelScrollbarMode
import eu.kanade.tachiyomi.ui.reader.setting.NovelPageSpread
import eu.kanade.tachiyomi.ui.reader.setting.NovelReadingLayout
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.clearMocks
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.mockk.verifySequence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference

class NovelWebViewScrollbarTest {

    @Test
    fun `initial native visibility honors hide without changing the Compose slider mode`() {
        val cases = listOf(
            Triple("none", false, false),
            Triple("none", true, false),
            Triple("horizontal", false, true),
            Triple("horizontal", true, false),
            Triple("vertical_left", false, true),
            Triple("vertical_left", true, false),
            Triple("vertical_right", false, true),
            Triple("vertical_right", true, false),
        )
        cases.forEach { (mode, hidden, visible) ->
            val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
                setNovelScrollbarMode(mode)
                novelHideWebViewScrollbar.set(hidden)
            }
            val native = NativeScrollbar(preferences)

            native.styler.applyScrollbarSettings()

            verifySequence {
                native.webView.isVerticalScrollBarEnabled = visible
                native.webView.isHorizontalScrollBarEnabled = false
                native.webView.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
                native.webView.isScrollbarFadingEnabled = true
                native.webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                native.webView.layoutDirection = View.LAYOUT_DIRECTION_LTR
            }
            confirmVerified(native.webView)
            assertEquals(
                mode,
                novelScrollbarMode(
                    preferences.novelShowProgressSlider.get(),
                    preferences.novelVerticalScrollbar.get(),
                    preferences.novelVerticalScrollbarPosition.get(),
                ),
            )
        }
    }

    @Test
    fun `live show and hide only change native visibility through controller reinstall and reflow`() = runTest {
        NovelReadingLayout.entries.forEach { layout ->
            val preferences = reactivePreferences().apply {
                novelReadingLayout.set(layout)
                novelPageSpread.set(NovelPageSpread.SINGLE)
            }
            val native = NativeScrollbar(preferences)
            native.styler.applyScrollbarSettings()
            val commands = mutableListOf<ReaderCommand>()
            val controller =
                NovelWebViewPagedController(mockk<Context>(), native.webView, preferences) { commands += it }
            controller.install(NovelContentDirection.LTR, infinite = false, chapterId = 1, enabled = layout.isPaged)
            val installedOverscroll = native.overScrollMode
            assertEquals(
                if (layout.isPaged) View.OVER_SCROLL_NEVER else View.OVER_SCROLL_IF_CONTENT_SCROLLS,
                installedOverscroll,
            )
            native.clearWrites()
            commands.clear()
            val lifetime = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            try {
                observe(preferences, lifetime, native.styler)
                runCurrent()
                native.assertNoWrites()

                preferences.novelHideWebViewScrollbar.set(true)
                runCurrent()
                native.assertVisibilityOnly(false)
                preferences.novelHideWebViewScrollbar.set(false)
                runCurrent()
                native.assertVisibilityOnly(true)
                preferences.setNovelScrollbarMode("none")
                runCurrent()
                native.assertVisibilityOnly(false)
                preferences.novelHideWebViewScrollbar.set(true)
                runCurrent()
                native.assertVisibilityOnly(false)
                preferences.setNovelScrollbarMode("horizontal")
                runCurrent()
                native.assertVisibilityOnly(false)

                // Side/size/direction changes remain Compose concerns, not visibility triggers.
                preferences.setNovelScrollbarMode("vertical_left")
                runCurrent()
                native.assertNoWrites()
                preferences.setNovelScrollbarMode("vertical_right")
                preferences.novelVerticalProgressSliderSize.set("full")
                runCurrent()
                native.assertNoWrites()
                assertEquals(installedOverscroll, native.overScrollMode)
                assertEquals(emptyList<ReaderCommand>(), commands)

                controller.reflow()
                controller.install(NovelContentDirection.LTR, infinite = false, chapterId = 2, enabled = layout.isPaged)
                native.clearWrites()
                commands.clear()
                preferences.novelHideWebViewScrollbar.set(false)
                runCurrent()
                native.assertVisibilityOnly(true)
                assertEquals(installedOverscroll, native.overScrollMode)
                assertEquals(emptyList<ReaderCommand>(), commands)

                controller.disable()
                native.clearWrites()
                preferences.novelHideWebViewScrollbar.set(true)
                runCurrent()
                native.assertVisibilityOnly(false)
                assertEquals(View.OVER_SCROLL_IF_CONTENT_SCROLLS, native.overScrollMode)
            } finally {
                lifetime.cancel()
                runCurrent()
            }
        }
    }

    @Test
    fun `observer stops with viewer scope and recreated native view uses the stored hide flag`() = runTest {
        val preferences = reactivePreferences()
        val first = NativeScrollbar(preferences)
        val lifetime = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        observe(preferences, lifetime, first.styler)
        runCurrent()
        preferences.novelHideWebViewScrollbar.set(true)
        runCurrent()
        first.assertVisibilityOnly(false)
        lifetime.cancel()
        runCurrent()

        preferences.novelShowProgressSlider.set(false)
        runCurrent()
        first.assertNoWrites()
        preferences.novelShowProgressSlider.set(true)
        runCurrent()
        first.assertNoWrites()

        val recreated = NativeScrollbar(preferences)
        recreated.styler.applyScrollbarSettings()
        verify { recreated.webView.isVerticalScrollBarEnabled = false }
        recreated.clearWrites()
        observe(preferences, backgroundScope, recreated.styler)
        runCurrent()
        recreated.assertNoWrites()
        preferences.novelHideWebViewScrollbar.set(false)
        runCurrent()
        recreated.assertVisibilityOnly(true)
        first.assertNoWrites()
    }

    private fun observe(preferences: ReaderPreferences, scope: CoroutineScope, styler: NovelWebViewStyler) {
        NovelWebViewPreferenceObserver(
            preferences = preferences,
            scope = scope,
            onStyleChanged = { error("Scrollbar visibility must not inject styles") },
            onScriptChanged = { error("Scrollbar visibility must not inject scripts") },
            onChapterReloadRequested = { error("Scrollbar visibility must not reload the chapter") },
            onBlockMediaChanged = { error("Scrollbar visibility must not change media policy") },
            onTtsSettingsChanged = { error("Scrollbar visibility must not change TTS settings") },
            onTtsImageModeChanged = { error("Scrollbar visibility must not change TTS image mode") },
            onTtsEngineChanged = { error("Scrollbar visibility must not change TTS engine") },
            onScrollbarVisibilityChanged = { styler.updateScrollbarVisibility() },
        ).observe()
    }

    private fun reactivePreferences(): ReaderPreferences {
        val stored = ReaderPreferences(InMemoryPreferenceStore())
        val preferences = spyk(stored)
        val show = ReactivePreference(stored.novelShowProgressSlider)
        val hide = ReactivePreference(stored.novelHideWebViewScrollbar)
        val vertical = ReactivePreference(stored.novelVerticalScrollbar)
        val position = ReactivePreference(stored.novelVerticalScrollbarPosition)
        val size = ReactivePreference(stored.novelVerticalProgressSliderSize)
        every { preferences.novelShowProgressSlider } returns show
        every { preferences.novelHideWebViewScrollbar } returns hide
        every { preferences.novelVerticalScrollbar } returns vertical
        every { preferences.novelVerticalScrollbarPosition } returns position
        every { preferences.novelVerticalProgressSliderSize } returns size
        return preferences
    }

    // The in-memory store emits once; emulate Android preference emissions without replacing the observer.
    private class ReactivePreference<T>(private val stored: Preference<T>) : Preference<T> by stored {
        private val updates = MutableStateFlow(stored.get())
        override fun changes() = updates
        override fun set(value: T) {
            stored.set(value)
            updates.value = value
        }
    }

    private class NativeScrollbar(preferences: ReaderPreferences) {
        val webView = mockk<WebView>(relaxed = true)
        val styler = mockk<NovelWebViewStyler>()
        var overScrollMode = -1
            private set

        init {
            // Execute the real native setup/updater, without constructing unrelated background storage.
            for ((name, value) in mapOf("preferences" to preferences, "webView" to webView)) {
                NovelWebViewStyler::class.java.getDeclaredField(name).apply { isAccessible = true }.set(styler, value)
            }
            every { webView.overScrollMode = any() } answers { overScrollMode = firstArg() }
            every { styler.applyScrollbarSettings(any()) } answers { callOriginal() }
            every { styler.updateScrollbarVisibility(any()) } answers { callOriginal() }
        }

        fun assertVisibilityOnly(visible: Boolean) {
            verifySequence {
                webView.isVerticalScrollBarEnabled = visible
                webView.isHorizontalScrollBarEnabled = false
            }
            verify(exactly = 0) {
                webView.overScrollMode = any()
                webView.layoutDirection = any()
                styler.applyScrollbarSettings(any())
            }
            confirmVerified(webView)
            clearWrites()
        }

        fun assertNoWrites() {
            confirmVerified(webView)
        }

        fun clearWrites() {
            clearMocks(webView, styler, answers = false)
        }
    }
}
