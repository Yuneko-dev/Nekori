package mihon.source.model

import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class PluginInputDraftsTest {
    @Test
    fun `number fields show whole values without losing fractional or small values`() {
        assertEquals("0", 0.0.pluginNumberText())
        assertEquals("0", (-0.0).pluginNumberText())
        assertEquals("10000000", 1e7.pluginNumberText())
        assertEquals("-1.25", (-1.25).pluginNumberText())
        assertEquals("0.000001", 1e-6.pluginNumberText())
    }

    @Test
    fun `integer keyboard follows the step and its origin not the current value`() {
        val field = range().copy(type = PluginInputKind.NUMBER, min = null, max = null, step = 1.0)
        assertTrue(field.wholeNumbersOnly)
        assertTrue(field.copy(min = -1.0, step = 2.0).wholeNumbersOnly)
        assertFalse(field.copy(step = null).wholeNumbersOnly)
        assertFalse(field.copy(step = 0.5).wholeNumbersOnly)
        val shifted = field.copy(min = 0.5)
        assertFalse(shifted.wholeNumbersOnly)
        assertEquals(1.5, PluginNumberDraft("1,5").candidate(shifted, Locale.FRANCE)!!.value)
        assertNull(PluginNumberDraft("1.5").candidate(field))
    }

    @Test
    fun `editing a token keeps its position and untouched source values intact`() {
        val tokens = persistentListOf("start", " opaque\n id ", "end")
        assertEquals(tokens, commitPluginToken(tokens, 1, " opaque\n id "))
        assertEquals(persistentListOf("start", "one", "two", "end"), commitPluginToken(tokens, 1, "one\n two"))
        assertEquals(persistentListOf("start", "end"), commitPluginToken(tokens, 1, "end"))
        assertEquals(
            persistentListOf("start", " label\n value ", "end"),
            commitPluginToken(tokens, 1, " label\n value ", suggestion = true),
        )
        assertEquals(persistentListOf("start", "", "end"), commitPluginToken(tokens, 1, "", suggestion = true))
    }

    @Test
    fun `numeric drafts retain incomplete text and do not round through Float`() {
        val number = range().copy(type = PluginInputKind.NUMBER)
        listOf("", "-", ".", "1e", "NaN", "Infinity", "1e999").forEach { text ->
            val draft = PluginNumberDraft(text)
            assertEquals(text, draft.text)
            assertNull(draft.candidate(number))
        }
        val exact = PluginNumberDraft("0.1234567890123456")
        assertEquals(0.1234567890123456, exact.candidate(number)!!.value)
        assertEquals("0.1234567890123456", exact.text)
        assertEquals(0.0, PluginNumberDraft("0").candidate(number)!!.value)
        assertEquals(-12.5, PluginNumberDraft("-12.5").candidate(number)!!.value)
        assertEquals(1.0, PluginNumberDraft("1.").candidate(number)!!.value)
    }

    @Test
    fun `numeric edits respect API bounds and steps relative to min or zero`() {
        val field = range().copy(min = -0.2, max = 0.4, step = 0.1)
        assertEquals(0.1, PluginNumberDraft("0.1").candidate(field)!!.value)
        for (bad in listOf("-0.3", "0.11", "0.45", "1e99")) assertNull(PluginNumberDraft(bad).candidate(field))
        val noMinimum = field.copy(min = null, step = 0.25)
        assertNull(PluginNumberDraft("-0.33").candidate(noMinimum))
        assertEquals(-0.25, PluginNumberDraft("-0.25").candidate(noMinimum)!!.value)
    }

    @Test
    fun `numeric input accepts the device decimal separator but not grouping or mixed separators`() {
        val vi = Locale.forLanguageTag("vi-VN")
        val field = range()
        assertEquals(1.5, PluginNumberDraft("1,5").candidate(field, vi)!!.value)
        assertEquals(1.5, PluginNumberDraft("1.5").candidate(field, vi)!!.value)
        assertNull(PluginNumberDraft("1.234,5").candidate(field, vi))
        assertNull(PluginNumberDraft("1,2,3").candidate(field, vi))
        assertNull(PluginNumberDraft("1,500").candidate(field, Locale.US))
    }

    @Test
    fun `template range exposes exactly its six authored values while number does not get a slider`() {
        val field = range().copy(min = 0.0, max = 5.0, step = 1.0)
        val slider = PluginRangeControl.from(field)!!
        assertEquals(4, slider.marks)
        assertEquals((0..5).map(Int::toDouble), slider.track.map { slider.valueAtIndex(it).value })
        for (index in slider.track) assertEquals(index, slider.index(slider.valueAtIndex(index).value))
        assertNull(PluginRangeControl.from(field.copy(type = PluginInputKind.NUMBER)))
    }

    @Test
    fun `slider reaches its decimal max without submitting a number just outside bounds`() {
        val field = range().copy(min = 0.0, max = 0.3, step = 0.1)
        val control = PluginRangeControl.from(field)!!
        val last = control.valueAtIndex(control.track.last)
        assertEquals(0.3, last.value)
        assertEquals(last, PluginNumberDraft(last.value.toString()).candidate(field))
        assertEquals(control.track.last, control.index(last.value))
    }

    @Test
    fun `an unrepresentable step grid never offers a keyboard fallback or a bogus slider`() {
        val field = range().copy(min = 1_000_000.0, max = 1_000_000.001, step = 0.0001)
        assertNull(PluginRangeControl.from(field))
        assertEquals(1_000_000.0, PluginNumberDraft("1000000").candidate(field)!!.value)
        val exact = range().copy(min = 1_000_000_000.0, max = 1_000_000_010.0, step = 1.0)
        assertEquals(1_000_000_005.0, PluginRangeControl.from(exact)!!.valueAtIndex(5).value)
    }

    @Test
    fun `paste adds trimmed distinct new entries without repairing existing values`() {
        val received = persistentListOf("", " raw ", "duplicate", "duplicate")
        assertEquals(
            persistentListOf("", " raw ", "duplicate", "duplicate", "raw", "two words", "a,b"),
            addPluginTextValues(received, " raw \n two words\n a,b\n duplicate\n\n"),
        )
        assertEquals(persistentListOf("", " raw ", "duplicate", "duplicate"), received)
    }

    @Test
    fun `suggestions preserve empty spaces and embedded newlines as one exact value`() {
        val received = persistentListOf("already")
        assertEquals(persistentListOf("already", " id \nvalue "), addPluginSuggestionValue(received, " id \nvalue "))
        assertEquals(persistentListOf("already", ""), addPluginSuggestionValue(received, ""))
        assertEquals(received, addPluginSuggestionValue(received, "already"))
    }

    @Test
    fun `unbounded fixed and editable ranges are distinguished without assuming bounds or a step`() {
        val field = range()
        assertNull(PluginRangeControl.from(field))
        assertNull(PluginRangeControl.from(field.copy(min = 2.0)))
        assertFalse(PluginRangeControl.isFixed(field.copy(min = 2.0)))
        val fixed = field.copy(min = 2.0, max = 2.0)
        assertTrue(PluginRangeControl.isFixed(fixed))
        assertNull(PluginRangeControl.from(fixed))
        assertTrue(PluginRangeControl.isFixed(field.copy(min = 2.0, max = 2.5, step = 1.0)))
        assertNull(PluginRangeControl.from(field.copy(min = -1e308, max = 1e308)))
        val dense = PluginRangeControl.from(field.copy(min = 0.0, max = 1.0, step = 0.000001))!!
        assertEquals(0..1_000_000, dense.track)
        assertEquals(0.5, dense.valueAtIndex(500_000).value)
        assertEquals(0, dense.marks)
        val continuous = PluginRangeControl.from(field.copy(min = -2.5, max = 2.5))!!
        assertEquals(-2.5, continuous.valueAtIndex(0).value)
        assertEquals(2.5, continuous.valueAtIndex(continuous.track.last).value)
        assertEquals(0.0, continuous.valueAtIndex(continuous.track.last / 2).value)
        val stepped = PluginRangeControl.from(field.copy(min = 0.0, max = 10.0, step = 3.0))!!
        assertEquals(0..3, stepped.track)
        assertEquals(9.0, stepped.valueAtIndex(3).value)
        assertEquals(3, stepped.index(9.0))
        assertEquals(6.0, stepped.valueAtIndex(2).value)
    }

    private fun range() = PluginInputNode.Field(
        key = "rating",
        label = "Rating",
        type = PluginInputKind.RANGE,
        defaultValue = PluginInputValue.NumberValue(0.0),
    )
}
