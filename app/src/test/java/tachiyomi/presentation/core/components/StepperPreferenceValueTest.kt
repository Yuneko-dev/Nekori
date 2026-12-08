package tachiyomi.presentation.core.components

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference

/** Tests the real backing preferences and conversion seam, not Compose mounting or button clicks. */
class StepperPreferenceValueTest {

    @Test
    fun `reading and parsing Float defaults uses actual defaults without writing them`() {
        val store = InMemoryPreferenceStore()
        val preferences = ReaderPreferences(store)
        for (control in floatControls(preferences)) {
            val pref = control.preference
            assertEquals(control.key, pref.key())
            assertEquals(control.defaultValue, pref.defaultValue())
            assertEquals(control.defaultValue, pref.get())
            val value = pref.get().toStepperValue(10)
            val input = formatStepperValue(value, 10)
            assertEquals(control.defaultText, formatStepperValue(value, 10, control.unit))
            assertEquals(value, parseStepperValue(input, 10, control.range))
            assertFalse(pref.isSet())
        }
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun `font and four margin defaults keep their integer values and keys`() {
        val store = InMemoryPreferenceStore()
        for (control in intControls(ReaderPreferences(store))) {
            val pref = control.preference
            assertEquals(control.key, pref.key())
            assertEquals(control.defaultValue, pref.defaultValue())
            assertEquals(control.defaultValue, pref.get())
            assertEquals(control.defaultText, formatStepperValue(pref.get(), unit = control.unit))
            assertEquals(pref.get(), parseStepperValue(pref.get().toString(), valueRange = control.range))
            assertFalse(pref.isSet())
        }
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun `rounding a stored Float and editing a draft never normalizes the stored value`() {
        val store = InMemoryPreferenceStore()
        val pref = ReaderPreferences(store).novelLineHeight
        pref.set(1.59f)
        val before = store.getAll().toMap()

        assertEquals(16, pref.get().toStepperValue(10))
        assertEquals("1.6x", formatStepperValue(pref.get().toStepperValue(10), 10, "x"))
        assertEquals(16, parseStepperValue("1.55", 10, 1..50))
        assertEquals(1.59f, pref.get())
        assertEquals(before, store.getAll())

        // This is the callback used by the Float overload for an explicit confirmation.
        pref.setStepperValue(requireNotNull(parseStepperValue("1.55", 10, 1..50)), 10)
        assertEquals(1.6f, ReaderPreferences(store).novelLineHeight.get())
        assertEquals(1.6f, store.getAll()["pref_novel_line_height"])
    }

    @Test
    fun `Float confirmation round trips each selected range as Floats not ticks`() {
        val store = InMemoryPreferenceStore()
        for (control in floatControls(ReaderPreferences(store))) {
            val pref = control.preference
            for (value in control.range) {
                val parsed = requireNotNull(parseStepperValue(formatStepperValue(value, 10), 10, control.range))
                pref.setStepperValue(parsed, 10)
                assertEquals(value, pref.get().toStepperValue(10))
                assertEquals(value / 10f, store.getAll()[control.key])
                assertTrue(store.getAll()[control.key] is Float)
            }
        }
    }

    @Test
    fun `explicit Default writes actual line indent spacing font and margin defaults`() {
        val store = InMemoryPreferenceStore()
        val preferences = ReaderPreferences(store)
        for (control in floatControls(preferences)) {
            val pref = control.preference
            pref.set(2.9f)
            pref.setStepperValue(pref.defaultValue().toStepperValue(10), 10)
            assertEquals(control.defaultValue, pref.get())
            assertEquals(control.defaultValue, store.getAll()[control.key])
            assertTrue(pref.isSet())
        }
        for (control in intControls(preferences)) {
            val pref = control.preference
            pref.set(control.defaultValue + 1)
            pref.set(pref.defaultValue())
            assertEquals(control.defaultValue, pref.get())
            assertEquals(control.defaultValue, store.getAll()[control.key])
            assertTrue(pref.isSet())
        }
    }

    @Test
    fun `reading an out of range setting leaves it and auto-load Always intact`() {
        val store = InMemoryPreferenceStore()
        val preferences = ReaderPreferences(store)
        preferences.novelLineHeight.set(6.0f)
        preferences.novelAutoLoadNextChapterAt.set(0)
        val before = store.getAll().toMap()

        val value = preferences.novelLineHeight.get().toStepperValue(10)
        assertEquals(60, value)
        assertEquals("6.0x", formatStepperValue(value, 10, "x"))
        assertNull(parseStepperValue(formatStepperValue(value, 10), 10, 1..50))
        assertEquals(6.0f, preferences.novelLineHeight.get())
        assertEquals(0, ReaderPreferences(store).novelAutoLoadNextChapterAt.get())
        assertEquals(before, store.getAll())
    }

    private fun floatControls(preferences: ReaderPreferences) = listOf(
        FloatControl(
            preferences.novelLineHeight,
            "pref_novel_line_height",
            1..50,
            "x",
            1.6f,
            "1.6x",
        ),
        FloatControl(
            preferences.novelParagraphIndent,
            "pref_novel_paragraph_indent",
            0..100,
            "em",
            0f,
            "0.0em",
        ),
        FloatControl(
            preferences.novelParagraphSpacing,
            "pref_novel_paragraph_spacing",
            0..30,
            "em",
            0.5f,
            "0.5em",
        ),
    )

    private fun intControls(preferences: ReaderPreferences) = listOf(
        IntControl(preferences.novelFontSize, "pref_novel_font_size", 10..40, "px", 16, "16px"),
        IntControl(preferences.novelMarginLeft, "pref_novel_margin_left", 0..100, "dp", 16, "16dp"),
        IntControl(preferences.novelMarginRight, "pref_novel_margin_right", 0..100, "dp", 16, "16dp"),
        IntControl(preferences.novelMarginTop, "pref_novel_margin_top", 0..300, "dp", 50, "50dp"),
        IntControl(preferences.novelMarginBottom, "pref_novel_margin_bottom", 0..300, "dp", 16, "16dp"),
    )

    private data class FloatControl(
        val preference: Preference<Float>,
        val key: String,
        val range: IntRange,
        val unit: String,
        val defaultValue: Float,
        val defaultText: String,
    )

    private data class IntControl(
        val preference: Preference<Int>,
        val key: String,
        val range: IntRange,
        val unit: String,
        val defaultValue: Int,
        val defaultText: String,
    )
}
