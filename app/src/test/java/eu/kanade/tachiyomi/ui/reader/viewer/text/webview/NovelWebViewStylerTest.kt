package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.util.DisplayMetrics
import android.util.TypedValue
import eu.kanade.presentation.reader.settings.CodeSnippet
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class NovelWebViewStylerTest {

    @Test
    fun `separator class requires both preferences and leaves margin CSS unchanged`() {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply { novelTheme.set("light") }
        val styler = styler(preferences)
        val original = styler.buildPayload()
        assertTrue("--reader-link-color: #000000" in original.css)
        assertTrue("a { color: var(--reader-link-color); }" in original.css)
        val className = "nekori-reader-hide-chapter-separator"
        assertFalse(className in original.bodyClasses)
        preferences.novelHideChapterSeparator.set(true)
        assertFalse(className in styler.buildPayload().bodyClasses)
        preferences.novelInfiniteScroll.set(true)
        assertTrue(className in styler.buildPayload().bodyClasses)
        assertEquals(original.css, styler.buildPayload().css)
        preferences.novelHideChapterSeparator.set(false)
        assertFalse(className in styler.buildPayload().bodyClasses)
    }

    @Test
    fun `payload respects explicit infiniteScrollEnabled and allowTextTransforms flags`() {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
            novelTheme.set("light")
            novelInfiniteScroll.set(true)
            novelHideChapterSeparator.set(true)
            novelHideChapterTitle.set(true)
        }
        val styler = styler(preferences)
        val enabled = styler.buildPayload(infiniteScrollEnabled = true, allowTextTransforms = true)
        assertTrue("nekori-reader-hide-chapter-separator" in enabled.bodyClasses)
        assertTrue("nekori-reader-hide-title" in enabled.bodyClasses)

        val gated = styler.buildPayload(infiniteScrollEnabled = false, allowTextTransforms = false)
        assertFalse("nekori-reader-hide-chapter-separator" in gated.bodyClasses)
        assertFalse("nekori-reader-hide-title" in gated.bodyClasses)
    }

    @Test
    fun `low contrast app primary cannot override the reader link fallback`() {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply { novelTheme.set("dark") }
        val css = styler(preferences, primary = 0xFF121212.toInt()).buildPayload().css

        assertTrue("--md-sys-color-primary: #121212" in css)
        assertTrue("--reader-link-color: #E0E0E0" in css)
        assertFalse("--reader-link-color: var(--md-sys-color-primary" in css)
    }

    @Test
    fun `feedback error follows live reader colors without replacing material error pairs`() {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply { novelTheme.set("light") }
        val styler = styler(preferences, error = 0xFFFFB4AB.toInt())
        val light = styler.buildPayload().css
        assertTrue("--reader-error-color: #BA1A1A" in light)
        assertTrue("--md-sys-color-error: #FFB4AB" in light)

        preferences.novelTheme.set("dark")
        val dark = styler.buildPayload().css
        assertTrue("--reader-error-color: #FFB4AB" in dark)
        assertTrue("--md-sys-color-error: #FFB4AB" in dark)

        preferences.novelTheme.set("custom")
        preferences.novelBackgroundColor.set(0xFFF4ECD8.toInt())
        preferences.novelFontColor.set(0xFF5B4636.toInt())
        assertTrue("--reader-error-color: #BA1A1A" in styler.buildPayload().css)

        preferences.novelBackgroundColor.set(0x80121212.toInt())
        preferences.novelFontColor.set(0xFF000000.toInt())
        val translucent = styler.buildPayload().css
        assertTrue("--reader-feedback-background-color: #818181" in translucent)
        assertTrue("--reader-error-color: #000000" in translucent)
    }

    private fun styler(
        preferences: ReaderPreferences,
        primary: Int? = null,
        error: Int? = null,
    ): NovelWebViewStyler {
        val theme = mockk<Resources.Theme> {
            every { resolveAttribute(any(), any(), any()) } returns false
        }
        if (primary != null) {
            every {
                theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, any(), true)
            } answers {
                secondArg<TypedValue>().data = primary
                true
            }
        }
        if (error != null) {
            every {
                theme.resolveAttribute(androidx.appcompat.R.attr.colorError, any(), true)
            } answers {
                secondArg<TypedValue>().data = error
                true
            }
        }
        val resources = mockk<Resources> {
            every { displayMetrics } returns DisplayMetrics().apply { density = 1f }
            every { configuration } returns Configuration()
        }
        val context = mockk<Context>()
        every { context.resources } returns resources
        every { context.theme } returns theme
        val styler = mockk<NovelWebViewStyler>(relaxed = true)
        val background = mockk<NovelWebViewBackground> { every { configJson() } returns "{}" }
        for ((name, value) in mapOf("context" to context, "preferences" to preferences, "background" to background)) {
            NovelWebViewStyler::class.java.getDeclaredField(name).apply { isAccessible = true }.set(styler, value)
        }
        every { styler.buildPayload() } answers { callOriginal() }
        every { styler.buildPayload(any(), any()) } answers { callOriginal() }
        every { styler["resolveFontFace"](any<String>(), any<Boolean>()) } returns ("" to "inherit")
        every { styler["decodedSnippets"](false) } returns emptyList<CodeSnippet>()
        return styler
    }

    @Test
    fun `repairing duplicate legacy IDs does not replay unchanged scripts`() {
        val legacy = CodeSnippet(title = "same", code = "x()", id = "legacy-x")
        val repaired = listOf(legacy, legacy.copy(id = "uuid"))
        val baseline = NovelWebViewStyler.remapRepairedSnippetIds(
            listOf(legacy, legacy),
            repaired,
            mapOf(legacy.id to legacy.code),
        )
        assertTrue(NovelWebViewStyler.snippetsToRun(repaired, true, baseline).isEmpty())
    }

    @Test
    fun `adding another identical snippet still executes the new item`() {
        val old = CodeSnippet(title = "same", code = "x()", id = "old")
        val added = old.copy(id = "new")
        val baseline = NovelWebViewStyler.remapRepairedSnippetIds(
            listOf(old),
            listOf(old, added),
            mapOf(old.id to old.code),
        )
        assertEquals(listOf(added), NovelWebViewStyler.snippetsToRun(listOf(old, added), true, baseline))
    }

    @Test
    fun `reorder or disable does not replay previously executed snippets`() {
        val a = CodeSnippet(title = "a", code = "a()", id = "a")
        val b = CodeSnippet(title = "b", code = "b()", id = "b")
        val baseline = mapOf(a.id to a.code, b.id to b.code)
        assertTrue(NovelWebViewStyler.snippetsToRun(listOf(b, a), true, baseline).isEmpty())
        assertTrue(NovelWebViewStyler.snippetsToRun(listOf(b), true, baseline).isEmpty())
    }

    @Test
    fun `replacing a modern item with the same code does not count as legacy repair`() {
        val old = CodeSnippet(title = "old", code = "run()", id = "modern-old")
        val added = old.copy(id = "modern-new")
        val baseline = NovelWebViewStyler.remapRepairedSnippetIds(
            listOf(old),
            listOf(added),
            mapOf(old.id to old.code),
        )
        assertEquals(listOf(added), NovelWebViewStyler.snippetsToRun(listOf(added), true, baseline))
    }

    @Test
    fun snippetCommandPreservesUserCodeBytes() {
        val code = "/*\r\n user */\nwindow.x = '</script>'"
        val command = NovelWebViewStyler.snippetCommand("saved", code)

        assertEquals("snippet.run", command.method)
        assertEquals(JsonPrimitive(code), command.payload["code"])
    }

    @Test
    fun `not reapplying runs every enabled snippet regardless of baseline`() {
        val snippets = listOf(CodeSnippet(title = "a", code = "1", id = "a"))
        val toRun = NovelWebViewStyler.snippetsToRun(
            snippets,
            reapplyChangedOnly = false,
            lastAppliedSnippetCode = mapOf("a" to "1"),
        )
        assertEquals(snippets, toRun)
    }

    @Test
    fun `reapply skips a snippet whose code matches the baseline`() {
        val snippets = listOf(CodeSnippet(title = "a", code = "1", id = "a"))
        val toRun = NovelWebViewStyler.snippetsToRun(
            snippets,
            reapplyChangedOnly = true,
            lastAppliedSnippetCode = mapOf("a" to "1"),
        )
        assertTrue(toRun.isEmpty())
    }

    @Test
    fun `reapply runs a snippet whose code changed since the baseline`() {
        val snippets = listOf(CodeSnippet(title = "a", code = "2", id = "a"))
        val toRun = NovelWebViewStyler.snippetsToRun(
            snippets,
            reapplyChangedOnly = true,
            lastAppliedSnippetCode = mapOf("a" to "1"),
        )
        assertEquals(snippets, toRun)
    }

    @Test
    fun `reapply runs a snippet absent from the baseline`() {
        val snippets = listOf(CodeSnippet(title = "new", code = "1", id = "new"))
        val toRun = NovelWebViewStyler.snippetsToRun(
            snippets,
            reapplyChangedOnly = true,
            lastAppliedSnippetCode = emptyMap(),
        )
        assertEquals(snippets, toRun)
    }

    @Test
    fun `reapply only runs the changed snippet among several`() {
        val unchanged = CodeSnippet(title = "u", code = "1", id = "u")
        val changed = CodeSnippet(title = "c", code = "2", id = "c")
        val toRun = NovelWebViewStyler.snippetsToRun(
            listOf(unchanged, changed),
            reapplyChangedOnly = true,
            lastAppliedSnippetCode = mapOf("u" to "1", "c" to "1"),
        )
        assertEquals(listOf(changed), toRun)
    }

    // nextAppliedSnippetCode

    @Test
    fun `append-mode baseline update lets a later revert be detected as changed`() {
        var baseline = mapOf("a" to "v1")

        val editedToV2 = listOf(CodeSnippet(title = "a", code = "v2", id = "a"))
        NovelWebViewStyler.snippetsToRun(editedToV2, reapplyChangedOnly = true, baseline)
        baseline = NovelWebViewStyler.nextAppliedSnippetCode(baseline, editedToV2)

        val revertedToV1 = listOf(CodeSnippet(title = "a", code = "v1", id = "a"))
        val toRun = NovelWebViewStyler.snippetsToRun(revertedToV1, reapplyChangedOnly = true, baseline)

        assertEquals(revertedToV1, toRun)
    }

    @Test
    fun `nextAppliedSnippetCode preserves entries absent from the current snippet set`() {
        val baseline = NovelWebViewStyler.nextAppliedSnippetCode(
            mapOf("oneShot" to "code"),
            enabledSnippets = listOf(CodeSnippet(title = "append", code = "v2", id = "append")),
        )
        assertEquals(mapOf("oneShot" to "code", "append" to "v2"), baseline)
    }
}
