package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.Filter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SourceFilterGroupSearchTest {

    @Test
    fun `search threshold counts direct children only`() {
        val fifteen = GroupFilter(List(15) { Flag("Option $it") })
        val sixteen = GroupFilter(List(16) { Flag("Option $it") })
        val nested = GroupFilter(listOf(GroupFilter(List(20) { Flag("Nested $it") })))
        val headersAndSeparatorsCountAsDirectChildren = GroupFilter(
            List(14) { Flag("Option $it") } + listOf(Filter.Header("Header"), Filter.Separator()),
        )

        assertFalse(shouldShowFilterGroupSearch(fifteen.indexedFilterChildren()))
        assertTrue(shouldShowFilterGroupSearch(sixteen.indexedFilterChildren()))
        assertFalse(shouldShowFilterGroupSearch(nested.indexedFilterChildren()))
        assertEquals(16, headersAndSeparatorsCountAsDirectChildren.indexedFilterChildren().size)
        assertTrue(shouldShowFilterGroupSearch(headersAndSeparatorsCountAsDirectChildren.indexedFilterChildren()))
    }

    @Test
    fun `search trims and matches labels without case sensitivity while preserving original references`() {
        val hidden = Flag("Hidden")
        val pinned = Flag("Pinned", state = true)
        val matching = Flag("Target")
        val duplicate = Flag("Target")
        val group = GroupFilter(listOf(hidden, pinned, matching, duplicate))

        val result = filterGroupSearchResults(group.indexedFilterChildren(), "  tArGeT  ")

        assertEquals(listOf(1, 2, 3), result.map { it.originalIndex })
        assertSame(pinned, result[0].filter)
        assertSame(matching, result[1].filter)
        assertSame(duplicate, result[2].filter)
        assertSame(matching, group.state[2])
    }

    @Test
    fun `all supported set states remain visible including first Select option`() {
        val selected = listOf(
            Flag("Checkbox", state = true),
            TriStateFilter("Include", Filter.TriState.STATE_INCLUDE),
            TriStateFilter("Exclude", Filter.TriState.STATE_EXCLUDE),
            TextFilter("Text", "value"),
            MultiTextFilter("Multi", listOf("value")),
            SelectFilter("Select", state = 0),
            SortFilter(Filter.Sort.Selection(index = 0, ascending = true)),
            GroupFilter(listOf(Flag("Nested checkbox", state = true))),
        )
        val unselected = listOf(
            Flag("Unchecked"),
            TriStateFilter("Ignored"),
            TextFilter("Blank", "  "),
            MultiTextFilter("Empty", emptyList()),
            SortFilter(null),
            GroupFilter(listOf(Flag("Nested unchecked"))),
        )

        val result = filterGroupSearchResults(
            (selected + unselected).mapIndexed { index, filter -> IndexedFilterChild(index, filter) },
            "no label matches",
        )

        assertEquals(selected.indices.toList(), result.map { it.originalIndex })
    }

    @Test
    fun `original indexes remain stable when filter state changes`() {
        val first = Flag("Duplicate")
        val second = Flag("Duplicate")
        val group = GroupFilter(listOf(first, second))

        val before = group.indexedFilterChildren()
        first.state = true
        val after = group.indexedFilterChildren()

        assertEquals(listOf(0, 1), before.map { it.originalIndex })
        assertEquals(listOf(0, 1), after.map { it.originalIndex })
        assertSame(first, after[0].filter)
        assertSame(second, after[1].filter)
    }

    @Test
    fun `blank query returns every canonical child without copying filters or state`() {
        val group = GroupFilter(List(16) { Flag("Option $it", state = it == 0) })
        val children = group.indexedFilterChildren()

        assertSame(children, filterGroupSearchResults(children, " \t\n"))
        assertEquals((0..15).toList(), children.map { it.originalIndex })
        children.forEach { assertSame(group.state[it.originalIndex], it.filter) }
    }

    @Test
    fun `production checkbox search keeps original values and duplicate label identity`() {
        val options = List(16) { index ->
            JsSource.JsCheckbox(if (index in 13..14) "Duplicate" else "Option $index", "value-$index")
        }
        val group = JsSource.JsCheckboxGroup("Labels", "original-key", options)
        options[0].state = true

        val visible = filterGroupSearchResults(group.indexedFilterChildren(), "duplicate")
        assertEquals(listOf(0, 13, 14), visible.map { it.originalIndex })
        assertSame(options[14], visible[2].filter)
        (visible[2].filter as Filter.CheckBox).state = true

        assertEquals(listOf("value-0", "value-14"), group.selectedValues())
        assertEquals(16, group.state.size)
        assertSame(options, group.state)
        assertEquals("original-key", group.key)
        assertEquals(
            listOf(0, 14),
            filterGroupSearchResults(group.indexedFilterChildren(), "no match").map { it.originalIndex },
        )
    }

    @Test
    fun `production tristate group pins included and excluded values without changing hidden state`() {
        val options = List(16) { JsSource.JsTriState("Option $it", "value-$it") }
        val group = JsSource.JsTriStateGroup("Labels", "original-key", options)
        options[2].state = Filter.TriState.STATE_INCLUDE
        options[11].state = Filter.TriState.STATE_EXCLUDE

        val visible = filterGroupSearchResults(group.indexedFilterChildren(), "  OPTION 15  ")
        assertEquals(listOf(2, 11, 15), visible.map { it.originalIndex })
        assertSame(options[15], visible.last().filter)
        (visible.last().filter as Filter.TriState).state = Filter.TriState.STATE_INCLUDE

        assertEquals(listOf("value-2", "value-15"), group.includedValues())
        assertEquals(listOf("value-11"), group.excludedValues())
        assertSame(options, group.state)
        assertEquals(Filter.TriState.STATE_IGNORE, options[14].state)
    }

    private class Flag(name: String, state: Boolean = false) : Filter.CheckBox(name, state)

    private class TriStateFilter(name: String, state: Int = Filter.TriState.STATE_IGNORE) :
        Filter.TriState(name, state)

    private class TextFilter(name: String, state: String) : Filter.Text(name, state)

    private class MultiTextFilter(name: String, state: List<String>) : Filter.MultiText(name, state)

    private class SelectFilter(name: String, state: Int) :
        Filter.Select<String>(name, arrayOf("First", "Second"), state)

    private class SortFilter(state: Filter.Sort.Selection?) :
        Filter.Sort("Sort", arrayOf("First", "Second"), state)

    private class GroupFilter(children: List<Filter<*>>) : Filter.Group<Filter<*>>("Group", children)
}
