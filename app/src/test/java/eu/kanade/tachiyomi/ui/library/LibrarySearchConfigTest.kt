package eu.kanade.tachiyomi.ui.library

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullAndEmptySource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.chapter.interactor.SearchChapterNames
import tachiyomi.domain.manga.interactor.SearchMangaMetadata

class LibrarySearchConfigTest {

    @Test
    fun `query B waits for both its lookups instead of borrowing A IDs`() = runTest {
        val fixture = SearchFixture("A")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        fixture.chapterLookups.single().result.complete(listOf(1L))
        fixture.metadataLookups.single().result.complete(SearchMangaMetadata.MatchIds(author = setOf(2L)))
        runCurrent()
        val first = results.single()

        fixture.queries.value = "B"
        runCurrent()
        assertEquals(listOf("A", "B"), fixture.chapterLookups.map { it.term })
        assertEquals(listOf("A", "B"), fixture.metadataLookups.map { it.term })
        assertSame(first, results.single())

        fixture.metadataLookups.last().result.complete(SearchMangaMetadata.MatchIds(author = setOf(20L)))
        runCurrent()
        assertSame(first, results.single(), "Even one completed B lookup must not publish a partial config")

        fixture.chapterLookups.last().result.complete(listOf(10L))
        runCurrent()
        assertEquals(listOf("A", "B"), results.map { it.spec?.term })
        assertEquals(setOf(10L), results.last().chapterMatchIds)
        assertEquals(setOf(20L), results.last().metadataMatchIds.author)
    }

    @Test
    fun `A to B to C cancels both B lookups and never publishes its late results`() = runTest {
        val fixture = SearchFixture("A")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        fixture.chapterLookups.single().result.complete(listOf(1L))
        fixture.metadataLookups.single().result.complete(SearchMangaMetadata.MatchIds(author = setOf(2L)))
        runCurrent()

        fixture.queries.value = "B"
        runCurrent()
        val chapterB = fixture.chapterLookups.last()
        val metadataB = fixture.metadataLookups.last()
        fixture.queries.value = "C"
        runCurrent()
        assertTrue(chapterB.cancelled)
        assertTrue(metadataB.cancelled)
        assertEquals(3, fixture.chapterLookups.size)
        assertEquals(3, fixture.metadataLookups.size)

        chapterB.result.complete(listOf(10L))
        metadataB.result.complete(SearchMangaMetadata.MatchIds(author = setOf(20L)))
        fixture.chapterLookups.last().result.complete(listOf(100L))
        fixture.metadataLookups.last().result.complete(SearchMangaMetadata.MatchIds(author = setOf(200L)))
        runCurrent()
        assertEquals(listOf("A", "C"), results.map { it.spec?.term })
        assertEquals(setOf(100L), results.last().chapterMatchIds)
        assertEquals(setOf(200L), results.last().metadataMatchIds.author)
    }

    @Test
    fun `clear cancels pending lookups and immediately publishes an empty search config`() = runTest {
        val fixture = SearchFixture("pending")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        val chapter = fixture.chapterLookups.single()
        val metadata = fixture.metadataLookups.single()

        fixture.queries.value = null
        runCurrent()
        assertTrue(chapter.cancelled)
        assertTrue(metadata.cancelled)
        assertNull(results.single().spec)
        assertEquals(emptySet<Long>(), results.single().chapterMatchIds)
        assertEquals(LibraryViewModel.MetadataMatchIds(), results.single().metadataMatchIds)

        chapter.result.complete(listOf(1L))
        metadata.result.complete(SearchMangaMetadata.MatchIds(description = setOf(2L)))
        runCurrent()
        assertEquals(1, results.size)
        assertEquals(1, fixture.chapterLookups.size)
        assertEquals(1, fixture.metadataLookups.size)
    }

    @Test
    fun `collector cancellation owns both concurrent lookups`() = runTest {
        val fixture = SearchFixture("pending")
        val results = mutableListOf<SearchConfig>()
        val collector = backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        val chapter = fixture.chapterLookups.single()
        val metadata = fixture.metadataLookups.single()

        collector.cancelAndJoin()
        assertTrue(chapter.cancelled)
        assertTrue(metadata.cancelled)
        chapter.result.complete(listOf(1L))
        metadata.result.complete(SearchMangaMetadata.MatchIds(author = setOf(2L)))
        runCurrent()
        assertTrue(results.isEmpty())
    }

    @Test
    fun `preference changes publish new flags regex and IDs together after lookup completes`() = runTest {
        val fixture = SearchFixture("^Book$")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        val originalRequest = fixture.metadataLookups.single()
        assertTrue(originalRequest.searchAuthor)
        assertTrue(originalRequest.searchArtist)
        assertTrue(originalRequest.searchDescription)
        assertTrue(originalRequest.searchAltTitle)
        assertNull(originalRequest.regex)
        fixture.chapterLookups.single().result.complete(listOf(1L))
        originalRequest.result.complete(SearchMangaMetadata.MatchIds(description = setOf(2L), altTitle = setOf(3L)))
        runCurrent()
        val first = results.single()

        fixture.preferences.value = fixture.preferences.value.copy(
            searchChapters = false,
            searchContent = false,
            useRegex = true,
            searchAltTitles = false,
            searchByUrl = true,
        )
        runCurrent()
        val request = fixture.metadataLookups.last()
        assertEquals(2, fixture.metadataLookups.size)
        assertEquals(1, fixture.chapterLookups.size)
        assertSame(first, results.single())
        assertTrue(first.searchContent)
        val firstSpec = requireNotNull(first.spec)
        assertFalse(firstSpec.useRegex)
        assertFalse(firstSpec.searchByUrl)
        assertTrue(request.searchAuthor)
        assertTrue(request.searchArtist)
        assertFalse(request.searchDescription)
        assertFalse(request.searchAltTitle)
        assertEquals("^Book$", request.regex?.pattern)

        request.result.complete(SearchMangaMetadata.MatchIds(author = setOf(20L), artist = setOf(30L)))
        runCurrent()
        val latest = results.last()
        val latestSpec = requireNotNull(latest.spec)
        assertEquals(2, results.size)
        assertFalse(latest.searchContent)
        assertTrue(latestSpec.useRegex)
        assertTrue(latestSpec.searchByUrl)
        assertSame(request.regex, latestSpec.termRegex, "DB and resident matching must share the compiled spec")
        assertEquals(emptySet<Long>(), latest.chapterMatchIds)
        assertEquals(
            LibraryViewModel.MetadataMatchIds(author = setOf(20L), artist = setOf(30L)),
            latest.metadataMatchIds,
        )
    }

    @Test
    fun `preference change cancels pending snapshot lookups even when query is unchanged`() = runTest {
        val fixture = SearchFixture("same query")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        val oldChapter = fixture.chapterLookups.single()
        val oldMetadata = fixture.metadataLookups.single()

        fixture.preferences.value = fixture.preferences.value.copy(searchContent = false)
        runCurrent()
        assertTrue(oldChapter.cancelled)
        assertTrue(oldMetadata.cancelled)
        assertEquals(2, fixture.chapterLookups.size)
        assertEquals(2, fixture.metadataLookups.size)
        assertTrue(results.isEmpty())
        assertFalse(fixture.metadataLookups.last().searchDescription)

        oldChapter.result.complete(listOf(1L))
        oldMetadata.result.complete(SearchMangaMetadata.MatchIds(description = setOf(2L)))
        fixture.chapterLookups.last().result.complete(listOf(10L))
        fixture.metadataLookups.last().result.complete(SearchMangaMetadata.MatchIds(artist = setOf(20L)))
        runCurrent()
        assertFalse(results.single().searchContent)
        assertEquals(setOf(10L), results.single().chapterMatchIds)
        assertEquals(LibraryViewModel.MetadataMatchIds(artist = setOf(20L)), results.single().metadataMatchIds)
    }

    @ParameterizedTest
    @ValueSource(strings = ["desc:pirate", "description:pirate"])
    fun `explicit description lookup ignores the default content checkbox`(query: String) = runTest {
        val fixture = SearchFixture(query)
        fixture.preferences.value = fixture.preferences.value.copy(searchChapters = false, searchContent = false)
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        assertTrue(fixture.chapterLookups.isEmpty())
        val request = fixture.metadataLookups.single()
        assertEquals("pirate", request.term)
        assertFalse(request.searchAuthor)
        assertFalse(request.searchArtist)
        assertTrue(request.searchDescription)
        assertFalse(request.searchAltTitle)

        request.result.complete(SearchMangaMetadata.MatchIds(description = setOf(7L)))
        runCurrent()
        assertEquals(LibrarySearchSpec.Field.DESCRIPTION, results.single().spec?.field)
        assertEquals(setOf(7L), results.single().metadataMatchIds.description)
        assertFalse(results.single().searchContent)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "id:12",
            "title:dragon",
            "author:writer",
            "artist:writer",
            "description:ship",
            "desc:ship",
            "tag:fantasy",
            "source:Local",
            "url:/raw//path",
        ],
    )
    fun `explicit non chapter fields do not wait for chapter name lookup`(query: String) = runTest {
        val fixture = SearchFixture(query)
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()

        assertTrue(fixture.chapterLookups.isEmpty())
        fixture.metadataLookups.forEach { it.result.complete(SearchMangaMetadata.MatchIds()) }
        runCurrent()

        assertEquals(1, results.size)
        val field = requireNotNull(results.single().spec).field
        assertFalse(field == LibrarySearchSpec.Field.CHAPTER || field == LibrarySearchSpec.Field.DEFAULT)
    }

    @Test
    fun `chapter prefix uses the parsed trimmed term and deduplicates returned IDs`() = runTest {
        val fixture = SearchFixture("ChApTeR:  Volume 1  ")
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        assertTrue(fixture.metadataLookups.isEmpty())
        val request = fixture.chapterLookups.single()
        assertEquals("Volume 1", request.term)
        request.result.complete(listOf(7L, 7L, 8L))
        runCurrent()
        assertEquals(LibrarySearchSpec.Field.CHAPTER, results.single().spec?.field)
        assertEquals(setOf(7L, 8L), results.single().chapterMatchIds)
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = ["title:dragon", "chapter:dragon", "tag:fantasy", "url:/raw//path", "chapter:"])
    fun `empty queries and resident fields do not start disabled or unneeded lookups`(query: String?) = runTest {
        val fixture = SearchFixture(query)
        fixture.preferences.value = fixture.preferences.value.copy(searchChapters = false)
        val results = mutableListOf<SearchConfig>()
        backgroundScope.launch { fixture.configs.toList(results) }
        runCurrent()
        assertTrue(fixture.chapterLookups.isEmpty())
        assertTrue(fixture.metadataLookups.isEmpty())
        assertEquals(emptySet<Long>(), results.single().chapterMatchIds)
        assertEquals(LibraryViewModel.MetadataMatchIds(), results.single().metadataMatchIds)
    }

    private class SearchFixture(query: String?) {
        val queries = MutableStateFlow(query)
        val preferences = MutableStateFlow(
            LibrarySearchPreferences(
                searchChapters = true,
                searchContent = true,
                useRegex = false,
                searchAltTitles = true,
                searchByUrl = false,
            ),
        )
        val chapterLookups = mutableListOf<ChapterLookup>()
        val metadataLookups = mutableListOf<MetadataLookup>()
        private val chapters = mockk<SearchChapterNames>()
        private val metadata = mockk<SearchMangaMetadata>()

        init {
            coEvery { chapters.await(any()) } coAnswers {
                ChapterLookup(firstArg()).also { chapterLookups += it }.await()
            }
            coEvery { metadata.await(any(), any(), any(), any(), any(), any()) } coAnswers {
                MetadataLookup(firstArg(), secondArg(), thirdArg(), arg(3), arg(4), arg(5))
                    .also { metadataLookups += it }.await()
            }
        }

        val configs get() = librarySearchConfigFlow(queries, preferences, chapters, metadata)
    }

    private open class GatedLookup<T> {
        val result = CompletableDeferred<T>()
        var cancelled = false
            private set

        suspend fun await(): T = try {
            result.await()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        }
    }

    private class ChapterLookup(val term: String) : GatedLookup<List<Long>>()

    private class MetadataLookup(
        val term: String,
        val regex: Regex?,
        val searchAuthor: Boolean,
        val searchArtist: Boolean,
        val searchDescription: Boolean,
        val searchAltTitle: Boolean,
    ) : GatedLookup<SearchMangaMetadata.MatchIds>()
}
