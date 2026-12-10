package tachiyomi.core.metadata.tachiyomi

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MangaDetailsTest {
    @Test
    fun legacyDetailsJson() {
        val json = """{"title":"T","author":"A","artist":"B","description":"D","genre":["G"],"status":2}"""
        val details = Json.decodeFromString<MangaDetails>(json)
        assertEquals("T", details.title)
        assertEquals("A", details.author)
        assertEquals("B", details.artist)
        assertEquals("D", details.description)
        assertEquals(listOf("G"), details.genre)
        assertEquals(2, details.status)
        assertEquals(Json.parseToJsonElement(json), Json.parseToJsonElement(Json.encodeToString(details)))
        assertEquals("{}", Json.encodeToString(MangaDetails()))
    }
}
