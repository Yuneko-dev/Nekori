package mihon.source.model

import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PluginInputDraftsTest {
    @Test
    fun `numeric drafts retain incomplete text and do not round through Float`() {
        listOf("", "-", ".", "1e", "NaN", "Infinity", "1e999").forEach { text ->
            val draft = PluginNumberDraft(text)
            assertEquals(text, draft.text)
            assertNull(draft.candidate())
        }
        val exact = PluginNumberDraft("0.1234567890123456")
        assertEquals(0.1234567890123456, exact.candidate()!!.value)
        assertEquals("0.1234567890123456", exact.text)
        assertEquals(0.0, PluginNumberDraft("0").candidate()!!.value)
        assertEquals(-12.5, PluginNumberDraft("-12.5").candidate()!!.value)
        assertEquals(1.0, PluginNumberDraft("1.").candidate()!!.value)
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
    fun `range has no invented bounds or fixed Int step and keeps numeric editing available`() {
        val field = range()
        assertNull(PluginRangeControl.from(field))
        assertNull(PluginRangeControl.from(field.copy(min = 2.0, max = 2.0)))
        assertNull(PluginRangeControl.from(field.copy(min = -1e308, max = 1e308)))
        assertNull(PluginRangeControl.from(field.copy(min = 0.0, max = 1.0, step = 0.000001)))
        val continuous = PluginRangeControl.from(field.copy(min = -2.5, max = 2.5))!!
        assertEquals(-2.5, continuous.candidate(0f).value)
        assertEquals(2.5, continuous.candidate(1f).value)
        val stepped = PluginRangeControl.from(field.copy(min = 0.0, max = 10.0, step = 3.0))!!
        assertEquals(9.0, stepped.candidate(1f).value)
        assertEquals(1f, stepped.position(9.0))
        assertEquals(6.0, stepped.candidate(0.6f).value)
    }

    private fun range() = PluginInputNode.Field(
        key = "rating",
        label = "Rating",
        type = PluginInputKind.RANGE,
        defaultValue = PluginInputValue.NumberValue(0.0),
    )
}
