package eu.kanade.domain.source.interactor

import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.model.FilterPresetList
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class ManageFilterPresetsTest {
    private val preferences = SourcePreferences(InMemoryPreferenceStore())
    private val manage = ManageFilterPresets(preferences)

    private class Flag(name: String, state: Boolean = false) : Filter.CheckBox(name, state)

    private fun filters(enabled: Boolean = false) = FilterList(Flag("Enabled", enabled))

    @Test
    fun `saved search query joins preset without changing the filter state json`() {
        val filterList = filters(true)
        assertTrue(manage.savePreset(1, "search", filterList, searchQuery = "novel query").isSuccess)
        val stored = preferences.filterPresets(1).get().presets.single()
        val queryMap = preferences.filterPresetQueries(1).get()
        val joined = manage.getPresets(1).presets.single()

        assertEquals("novel query", joined.searchQuery)
        assertEquals(mapOf(stored.id to "novel query"), queryMap)
        assertNull(stored.searchQuery)
        assertEquals(ManageFilterPresets.serializeFilters(filterList), stored.filterState)
    }

    @Test
    fun `default preset is saved without search text and query preset cannot be made default`() {
        manage.savePreset(1, "default", filters(true), setAsDefault = true, searchQuery = "ignored")
        val default = manage.getPresets(1).presets.single()
        assertTrue(default.isDefault)
        assertNull(default.searchQuery)

        val queryPreset = FilterPreset(99, 1, "query", "[]")
        preferences.filterPresets(1).set(FilterPresetList(listOf(default, queryPreset)))
        preferences.filterPresetQueries(1).set(mapOf(queryPreset.id to "saved"))
        manage.setDefaultPreset(1, queryPreset.id)

        assertEquals(default.id, preferences.filterPresets(1).get().presets.single { it.isDefault }.id)
        assertEquals("saved", manage.getPreset(1, queryPreset.id)?.searchQuery)
    }

    @Test
    fun `deleting preset removes only its query mapping`() {
        val first = FilterPreset(10, 1, "first", "[]")
        val second = FilterPreset(11, 1, "second", "[]")
        preferences.filterPresets(1).set(FilterPresetList(listOf(first, second)))
        preferences.filterPresetQueries(1).set(mapOf(first.id to "first query", second.id to "second query"))

        manage.deletePreset(1, first.id)

        assertNull(manage.getPreset(1, first.id))
        assertEquals("second query", manage.getPreset(1, second.id)?.searchQuery)
        assertEquals(setOf(second.id), preferences.filterPresetQueries(1).get().keys)
    }

    @Test
    fun `marking filter-only preset default preserves opaque filter state`() {
        val stored = FilterPreset(40, 1, "opaque", "{\"future\": [1,2]} ", isDefault = false)
        preferences.filterPresets(1).set(FilterPresetList(listOf(stored)))

        manage.setDefaultPreset(1, stored.id)

        assertEquals(stored.filterState, preferences.filterPresets(1).get().presets.single().filterState)
        assertTrue(preferences.filterPresets(1).get().presets.single().isDefault)
        assertEquals(stored.filterState, manage.getDefaultPresetState(1))
    }

    private fun preset(id: Long) = FilterPreset(id = id, sourceId = 1L, name = "p$id", filterState = "[]")

    @Test
    fun `favorite flag is saved and toggled`() {
        manage.savePreset(1L, "p", filters(true), favorite = false)
        val id = manage.getPresets(1L).presets.single().id
        assertFalse(manage.getPresets(1L).presets.single().isFavorite)

        manage.setFavorite(1L, id, true)
        assertTrue(manage.getPresets(1L).presets.single().isFavorite)

        manage.setFavorite(1L, id, false)
        assertFalse(manage.getPresets(1L).presets.single().isFavorite)
    }

    @Test
    fun `findDuplicate matches the name or the same filters and search text`() {
        manage.savePreset(1L, "Mine", filters(true), searchQuery = "q")

        assertEquals("Mine", manage.findDuplicate(1L, " mine ", filters(false), null)?.name)
        assertEquals("Mine", manage.findDuplicate(1L, "other", filters(true), "q")?.name)
        assertNull(manage.findDuplicate(1L, "other", filters(true), null))
        assertNull(manage.findDuplicate(1L, "other", filters(false), "q"))
    }

    @Test
    fun `findDuplicateState matches canonical state or name`() {
        val canonical = """{"schemaVersion":1,"values":{"k":{"type":"text","value":"v"}}}"""
        manage.savePresetState(1L, "PluginPreset", canonical, searchQuery = "q", favorite = false)

        assertEquals("PluginPreset", manage.findDuplicateState(1L, " pluginpreset ", "{}", null)?.name)
        assertEquals("PluginPreset", manage.findDuplicateState(1L, "other", canonical, "q")?.name)
        assertNull(manage.findDuplicateState(1L, "other", canonical, null))
        assertFalse(manage.getPresets(1L).presets.single().isFavorite)
    }

    @Test
    fun `presets saved back to back get distinct ids`() {
        repeat(3) { manage.savePreset(1L, "p$it", filters(true)) }

        assertEquals(3, manage.getPresets(1L).presets.map { it.id }.distinct().size)
    }

    @Test
    fun `movePreset reorders the stored list`() {
        preferences.filterPresets(1L).set(FilterPresetList(listOf(preset(1), preset(2), preset(3))))

        manage.movePreset(1L, 3L, 0)
        assertEquals(listOf(3L, 1L, 2L), manage.getPresets(1L).presets.map { it.id })

        manage.movePreset(1L, 3L, 99)
        assertEquals(listOf(1L, 2L, 3L), manage.getPresets(1L).presets.map { it.id })
    }

    @Test
    fun `getPresetsFlow combines preset list and query changes`() = runBlocking {
        manage.savePreset(1L, "p1", filters(true), searchQuery = "hello")
        val emitted = manage.getPresetsFlow(1L).first()
        assertEquals(1, emitted.size)
        assertEquals("hello", emitted.single().searchQuery)
        assertTrue(emitted.single().isFavorite)
    }
}
