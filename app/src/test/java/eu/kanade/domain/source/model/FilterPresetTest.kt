package eu.kanade.domain.source.model

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FilterPresetTest {
    @Test
    fun `legacy preset JSON decodes without search query and defaults isFavorite to true`() {
        val legacy = """{"presets":[{"id":1,"sourceId":2,"name":"a","filterState":"[]","isDefault":true}]}"""

        val preset = Json.decodeFromString<FilterPresetList>(legacy).presets.single()

        assertNull(preset.searchQuery)
        assertEquals("a", preset.name)
        assertTrue(preset.isFavorite)
    }

    @Test
    fun `unfavorited preset survives JSON roundtrip`() {
        val list = FilterPresetList(listOf(FilterPreset(1, 2, "a", "[]", isFavorite = false)))
        val json = Json { ignoreUnknownKeys = true }

        val encoded = json.encodeToString(FilterPresetList.serializer(), list)
        val decoded = json.decodeFromString<FilterPresetList>(encoded).presets.single()

        assertFalse(decoded.isFavorite)
    }

    @Test
    fun `search query remains outside serialized preset JSON`() {
        val list = FilterPresetList(listOf(FilterPreset(1, 2, "a", "[]", searchQuery = "text")))

        val encoded = Json.encodeToString(FilterPresetList.serializer(), list)

        assertFalse("searchQuery" in encoded)
        assertNull(Json.decodeFromString<FilterPresetList>(encoded).presets.single().searchQuery)
    }
}
