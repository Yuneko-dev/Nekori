package mihon.source.model

import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PluginBrowseStateTest {
    private val inputs = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"text","key":"q/#","label":"Query","defaultValue":""}],"values":{"q/#":""}}""",
        PluginInputSchemaKind.FILTER,
    )
    private val homepage =
        PluginHomepage(persistentListOf(PluginHomepageEntry.Custom("Display", "raw/#"), PluginHomepageEntry.Latest))
    private fun initial(query: String? = null) = PluginBrowseState.initial(homepage, inputs, query)
    private fun values(text: String) = inputs.values.put("q/#", PluginInputValue.StringValue(text))

    @Test
    fun `neutral open chooses actual first custom action and keeps filters omitted`() {
        val state = initial()
        assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Custom("raw/#")), state.request)
        assertNull(state.request!!.filters)
        assertNull(PluginBrowseState.initial(PluginHomepage(persistentListOf()), inputs, null).request)
    }

    @Test
    fun `filter apply uses search and explicit card selection clears filters`() {
        listOf(PluginHomepageAction.Custom("raw/#"), PluginHomepageAction.Latest).forEach { action ->
            val state = initial().select(action).openFilters().copy(draftValues = values("filtered")).apply()
            assertEquals(SubmittedPluginListing.Search("", values("filtered")), state.request)
            assertNull(state.committedQuery)
            assertEquals(action, state.rememberedAction)
            val page = CanonicalPluginMapper.encodeListing(state.request!!, 3)
            assertEquals(setOf("page", "query", "filters"), page.keys)
            assertEquals(SubmittedPluginListing.Homepage(action), state.select(action).request)
            assertEquals(inputs.values, state.select(action).draftValues)
            assertEquals(SubmittedPluginListing.Search("book", values("filtered")), state.search("book").request)
        }
    }

    @Test
    fun `typing never submits and filter Apply ignores uncommitted toolbar text`() {
        val state = initial("committed").copy(toolbarQuery = "unsent").openFilters()
        assertEquals("committed", state.committedQuery)
        assertEquals("committed", state.apply().committedQuery)
        val action = initial().copy(toolbarQuery = "unsent").openFilters().apply().request
        assertEquals(SubmittedPluginListing.Search("", inputs.values), action)
    }

    @Test
    fun `staging multiple presets Cancel restores original null toolbar and draft`() {
        val original = initial().copy(draftValues = values("original draft"))
        val staged = original.stage(1, "one", values("one")).stage(2, "two", values("two"))
        assertEquals(original.request, staged.request)
        val cancelled = staged.dismiss()
        assertNull(cancelled.toolbarQuery)
        assertEquals(values("original draft"), cancelled.draftValues)
        assertNull(cancelled.pending)
    }

    @Test
    fun `filter-only preset removes preset query but preserves a user query`() {
        val owned = initial().stage(1, "owned", values("one")).apply()
        assertEquals("owned", owned.appliedPresetQuery)
        val cleared = owned.stage(2, null, values("two")).apply()
        assertEquals(SubmittedPluginListing.Search("", values("two")), cleared.request)
        assertNull(cleared.appliedPresetQuery)
        assertEquals(2L, cleared.presetId)
        val userOwned = owned.search("owned")
        assertNull(userOwned.appliedPresetQuery)
        assertEquals("owned", userOwned.stage(2, null, values("two")).apply().committedQuery)
    }

    @Test
    fun `Reset stages owned-query clearing and Cancel preserves submitted snapshot`() {
        val original = initial().stage(1, "preset", values("preset")).apply().openFilters()
        val reset = original.reset(inputs.values)
        assertEquals(original.request, reset.request)
        assertEquals(original.request, reset.dismiss().request)
        assertEquals(values("preset"), reset.dismiss().draftValues)
        assertEquals(SubmittedPluginListing.Search("", inputs.values), reset.apply().request)
        assertEquals(inputs.values, reset.apply().request!!.filters)
    }

    @Test
    fun `explicit blank search returns remembered actual action while exact query text survives`() {
        val state = initial().select(PluginHomepageAction.Latest).search(" O'Brien /# ")
        assertEquals(" O'Brien /# ", state.committedQuery)
        assertEquals(PluginHomepageAction.Latest, (state.search("").request as SubmittedPluginListing.Homepage).action)
    }

    @Test
    fun `unchanged Apply preserves presetId while edited draft clears it`() {
        val active = initial().stage(7L, null, values("filtered")).apply().openFilters()

        assertEquals(7L, active.apply().presetId)
        assertNull(active.copy(draftValues = values("changed")).apply().presetId)
    }
}
