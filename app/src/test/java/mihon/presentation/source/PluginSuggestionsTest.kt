package mihon.presentation.source

import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PluginSuggestionsTest {
    private val inputs = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"text","key":"q","label":"Q","defaultValue":"","autocomplete":true}],"values":{"q":""}}""",
        PluginInputSchemaKind.FILTER,
    )

    @Test
    fun `requests debounce cache exact values and context stamp with six visible results`() = runTest {
        var calls = 0
        var stamp = 1L
        val model = PluginSuggestions(this, "source", "session", PluginInputSchemaKind.FILTER, { stamp }) { _, _, _ ->
            calls++
            List(10) {
                PluginInputOption("Label $it", " id $it ")
            }.let { kotlinx.collections.immutable.persistentListOf(*it.toTypedArray()) }
        }
        model.query(inputs, inputs.values, "q", "ab")
        advanceTimeBy(249)
        runCurrent()
        assertEquals(0, calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(6, model.state.value.getValue("q").options.size)
        model.query(inputs, inputs.values, "q", "ab")
        assertEquals(1, calls)
        val changedValues = inputs.values.put("q", PluginInputValue.StringValue("changed"))
        model.query(inputs, changedValues, "q", "ab")
        advanceTimeBy(250)
        runCurrent()
        assertEquals(2, calls)
        stamp++
        model.query(inputs, changedValues, "q", "ab")
        advanceTimeBy(250)
        runCurrent()
        assertEquals(3, calls)
        model.clear()
    }

    @Test
    fun `late noncooperative old query cannot replace newer results`() = runTest {
        val release = CompletableDeferred<Unit>()
        val model = PluginSuggestions(this, "source", null, PluginInputSchemaKind.SETTING, { 0 }) { _, query, _ ->
            if (query == "old") withContext(NonCancellable) { release.await() }
            persistentListOf(PluginInputOption(query, query))
        }
        model.query(inputs, inputs.values, "q", "old")
        advanceTimeBy(250)
        runCurrent()
        model.query(inputs, inputs.values, "q", "new")
        advanceTimeBy(250)
        runCurrent()
        assertEquals("new", model.state.value.getValue("q").query)
        release.complete(Unit)
        runCurrent()
        assertEquals("new", model.state.value.getValue("q").query)
        model.query(inputs, inputs.values, "q", "x")
        assertTrue(model.state.value.isEmpty())
        model.clear()
    }
}
