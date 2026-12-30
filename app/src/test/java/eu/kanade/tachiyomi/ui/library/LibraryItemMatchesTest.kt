package eu.kanade.tachiyomi.ui.library

import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

class LibraryItemMatchesTest {

    private fun item(
        id: Long = 1L,
        title: String = "Naruto",
        author: String? = null,
        artist: String? = null,
        genre: List<String>? = null,
        url: String = "",
    ): LibraryItem {
        val manga = Manga.create().copy(
            id = id,
            title = title,
            author = author,
            artist = artist,
            genre = genre,
            url = url,
        )
        return LibraryItem(
            libraryManga = LibraryManga(
                manga = manga,
                categories = emptyList(),
                totalChapters = 0,
                readCount = 0,
                bookmarkCount = 0,
                latestUpload = null,
                chapterFetchedAt = null,
                lastRead = null,
            ),
        )
    }

    private fun spec(query: String, useRegex: Boolean = false, searchByUrl: Boolean = false) =
        LibrarySearchSpec.parse(query, useRegex, searchByUrl)

    // Supply the displayed source name without needing SourceManager/SourcePreferences on LibraryItem.
    private fun searchableItem(genre: List<String>? = null): LibraryItem {
        val row = spyk(item(title = "Winter Moon", url = "/works/712", genre = genre), recordPrivateCalls = true)
        every { row getProperty "sourceName" } returns "River Press"
        return row
    }

    @Test
    fun `default search combines positive and negated terms across resident fields`() {
        val row = searchableItem(listOf("Mystery", "Fantasy"))
        assertTrue(row.matches(spec(" , ")))
        assertTrue(row.matches(spec("wint.r, press, fant.*, -horror", useRegex = true)))
        assertFalse(row.matches(spec("winter, -press")))
        assertFalse(row.matches(spec("winter, horror")))
    }

    @Test
    fun `default URL and tag matches respect independent switches`() {
        val row = searchableItem(listOf("Mystery"))
        assertTrue(row.matches(spec("712", searchByUrl = true), searchContent = false))
        assertFalse(row.matches(spec("712")))
        assertTrue(row.matches(spec("mystery")))
        assertFalse(row.matches(spec("mystery", searchByUrl = true), searchContent = false))
        assertFalse(searchableItem().matches(spec("mystery")))
    }

    @Test
    fun `default search accepts whole-query database hits for this item only`() {
        val row = searchableItem()
        val query = spec("missing, elsewhere")
        val own = setOf(row.id)
        val other = setOf(row.id + 1)
        val metadataHits = listOf(
            metaIds(author = own),
            metaIds(artist = own),
            metaIds(description = own),
            LibraryViewModel.MetadataMatchIds(altTitle = own),
        )
        for (hits in metadataHits) {
            assertTrue(row.matches(query, metadataMatchIds = hits))
        }
        assertTrue(row.matches(query, chapterMatchIds = own))
        assertFalse(row.matches(query, other, LibraryViewModel.MetadataMatchIds(other, other, other, other)))
    }

    private fun metaIds(
        author: Set<Long> = emptySet(),
        artist: Set<Long> = emptySet(),
        description: Set<Long> = emptySet(),
    ) = LibraryViewModel.MetadataMatchIds(author = author, artist = artist, description = description)

    @Test
    fun `title prefix matches substring case-insensitively`() {
        assertTrue(item(title = "One Piece").matches(spec("title:piece")))
        assertFalse(item(title = "One Piece").matches(spec("title:bleach")))
    }

    @Test
    fun `title prefix supports regex`() {
        assertTrue(item(title = "Naruto").matches(spec("title:nar.*to", useRegex = true)))
    }

    @Test
    fun `author prefix is matched via metadataMatchIds not the in-memory field`() {
        val it = item(id = 3L)
        assertTrue(it.matches(spec("author:oda"), metadataMatchIds = metaIds(author = setOf(3L))))
        assertFalse(it.matches(spec("author:oda"), metadataMatchIds = metaIds(author = setOf(4L))))
    }

    @Test
    fun `artist prefix is matched via metadataMatchIds`() {
        val it = item(id = 9L)
        assertTrue(it.matches(spec("artist:x"), metadataMatchIds = metaIds(artist = setOf(9L))))
        assertFalse(it.matches(spec("artist:x"), metadataMatchIds = metaIds(artist = emptySet())))
    }

    @Test
    fun `description is matched via metadataMatchIds not the in-memory field`() {
        val it = item(id = 7L)
        assertTrue(it.matches(spec("desc:pirate"), metadataMatchIds = metaIds(description = setOf(7L))))
        assertFalse(it.matches(spec("desc:pirate"), metadataMatchIds = metaIds(description = setOf(8L))))
    }

    @Test
    fun `chapter prefix is matched via chapterMatchIds`() {
        val it = item(id = 5L)
        assertTrue(it.matches(spec("chapter:vol"), chapterMatchIds = setOf(5L)))
        assertFalse(it.matches(spec("chapter:vol"), chapterMatchIds = emptySet()))
    }

    @Test
    fun `tag prefix matches any genre`() {
        assertTrue(item(genre = listOf("Action", "Comedy")).matches(spec("tag:comedy")))
        assertFalse(item(genre = listOf("Action")).matches(spec("genre:horror")))
    }

    @Test
    fun `a mood is found like a tag`() {
        val row = item(genre = listOf("Action")).copy(moods = listOf("Cozy"))
        assertTrue(row.matches(spec("tag:cozy")))
        assertTrue(row.matches(spec("tag:action")))
        assertFalse(row.matches(spec("tag:dark")))
        assertTrue(item(genre = null).copy(moods = listOf("Cozy")).matches(spec("cozy")))
    }

    @Test
    fun `url prefix matches url`() {
        assertTrue(item(url = "/manga/123").matches(spec("url:/manga/")))
    }

    @Test
    fun `id prefix matches numeric id`() {
        assertTrue(item(id = 99L).matches(spec("id:99")))
        assertFalse(item(id = 99L).matches(spec("id:100")))
    }

    @Test
    fun `invalid title regex falls back to a case insensitive literal`() {
        val query = spec("title:[draft", useRegex = true)
        assertTrue(item(title = "[DRAFT] Winter Moon").matches(query))
        assertFalse(item(title = "Draft Winter Moon").matches(query))
    }

    @Test
    fun `explicit tag search bypasses content preference but requires a stored tag`() {
        val query = spec("tag:fantasy")
        assertTrue(item(genre = listOf("Fantasy")).matches(query, searchContent = false))
        assertFalse(item(title = "Fantasy", genre = null).matches(query))
    }

    @Test
    fun `invalid id queries never select a row even if its title matches`() {
        val row = item(id = 0, title = "unknown")
        assertFalse(row.matches(spec("id:unknown")))
        assertFalse(row.matches(spec("id:9223372036854775808")))
    }

    @Test
    fun `explicit source search ignores title genre and unrelated database hits`() {
        val row = searchableItem(listOf("Winter"))
        assertTrue(row.matches(spec("source:^river.*press$", useRegex = true), searchContent = false))
        assertFalse(row.matches(spec("source:winter"), chapterMatchIds = setOf(row.id)))
    }

    @Test
    fun `grid distinguishes hidden counts from zero and retains large unread totals`() {
        val hidden = item()
        val unread = Int.MAX_VALUE.toLong() + 1
        val visible = hidden.copy(downloadCount = 0, unreadCount = unread, isLocal = true, sourceLanguage = "vi")

        assertEquals(LibraryItem.Badges(-1, -1, false, ""), hidden.badges)
        assertEquals(LibraryItem.Badges(0, unread, true, "vi"), visible.badges)
    }
}
