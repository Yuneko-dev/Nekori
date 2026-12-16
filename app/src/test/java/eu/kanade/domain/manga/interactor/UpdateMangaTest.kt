package eu.kanade.domain.manga.interactor

import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo.Companion.writeInto
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Instant

class UpdateMangaTest {

    private fun updateManga(mangaRepository: MangaRepository) = UpdateManga(
        mangaRepository = mangaRepository,
        fetchInterval = mockk(relaxed = true),
        getLibraryManga = mockk<GetLibraryManga>(relaxed = true),
    )

    private fun libraryPreferences() = mockk<LibraryPreferences>(relaxed = true).also {
        every { it.updateMangaMetadata.get() } returns true
        every { it.updateMangaTitles.get() } returns false
    }

    @Test
    fun `custom author, description, genre and status survive a refresh`() = runBlocking {
        val localManga = Manga.create().copy(
            id = 1L,
            favoriteAt = Instant.fromEpochMilliseconds(1L),
            author = "My author",
            description = "My description",
            genre = listOf("My genre"),
            status = 5L,
        )
        val memo = CustomMangaInfo(
            author = "My author",
            description = "My description",
            genre = listOf("My genre"),
            status = 5L,
        ).writeInto(JsonObject(emptyMap()))

        val remoteManga = SManga.create().apply {
            title = localManga.title
            author = "Scraped author"
            description = "Scraped description"
            genre = "Scraped genre"
            status = SManga.ONGOING
        }

        val mangaRepository = mockk<MangaRepository>(relaxed = true)
        var saved: MangaUpdate? = null
        coEvery { mangaRepository.updateWithMemo(localManga.id, any()) } coAnswers {
            secondArg<(JsonObject) -> MangaUpdate?>().invoke(memo).also { saved = it }
        }

        updateManga(mangaRepository).awaitUpdateFromSource(
            localManga = localManga,
            remoteManga = remoteManga,
            manualFetch = true,
            coverCache = mockk(relaxed = true),
            libraryPreferences = libraryPreferences(),
            downloadManager = mockk(relaxed = true),
        )

        val update = requireNotNull(saved)
        assertEquals("My author", update.author)
        assertEquals("My description", update.description)
        assertEquals(listOf("My genre"), update.genre)
        assertEquals(5L, update.status)
    }

    @Test
    fun `fields flow through from source when no override is stored`() = runBlocking {
        val localManga = Manga.create().copy(id = 1L, favoriteAt = Instant.fromEpochMilliseconds(1L))
        val remoteManga = SManga.create().apply {
            title = "Title"
            author = "Scraped author"
            description = "Scraped description"
            genre = "Scraped genre"
            status = SManga.ONGOING
        }

        val mangaRepository = mockk<MangaRepository>(relaxed = true)
        var saved: MangaUpdate? = null
        coEvery { mangaRepository.updateWithMemo(localManga.id, any()) } coAnswers {
            secondArg<(JsonObject) -> MangaUpdate?>().invoke(JsonObject(emptyMap())).also { saved = it }
        }

        updateManga(mangaRepository).awaitUpdateFromSource(
            localManga = localManga,
            remoteManga = remoteManga,
            manualFetch = true,
            coverCache = mockk(relaxed = true),
            libraryPreferences = libraryPreferences(),
            downloadManager = mockk(relaxed = true),
        )

        val update = requireNotNull(saved)
        assertEquals("Scraped author", update.author)
        assertEquals("Scraped description", update.description)
        assertEquals(listOf("Scraped genre"), update.genre)
        assertEquals(SManga.ONGOING.toLong(), update.status)
    }

    @Test
    fun `batched metadata update preserves newer chapter flags and defers cache writes`() = runBlocking {
        val localManga = Manga.create().copy(id = 1L, favoriteAt = Instant.fromEpochMilliseconds(1L), chapterFlags = 0L)
        val remoteManga = SManga.create().apply {
            title = "Title"
            author = "Updated author"
        }
        val repository = mockk<MangaRepository>(relaxed = true)
        coEvery { repository.updateWithMemo(localManga.id, any()) } coAnswers {
            secondArg<(JsonObject) -> MangaUpdate?>().invoke(JsonObject(emptyMap()))
        }
        val library = mockk<GetLibraryManga>(relaxed = true)
        val updates = mutableMapOf<Long, (Manga) -> Manga>()

        UpdateManga(repository, mockk(relaxed = true), library).awaitUpdateFromSource(
            localManga = localManga,
            remoteManga = remoteManga,
            manualFetch = false,
            coverCache = mockk(relaxed = true),
            libraryPreferences = libraryPreferences(),
            downloadManager = mockk(relaxed = true),
            onLibraryCacheUpdate = { id, update -> updates[id] = update },
        )

        val updated = updates.getValue(localManga.id)(localManga.copy(chapterFlags = 1L))
        assertEquals("Updated author", updated.author)
        assertEquals(1L, updated.chapterFlags)
        coVerify(exactly = 0) { library.applyMangaDetailUpdate(any(), any()) }
    }

    @Test
    fun `source metadata persists with visible metadata disabled and cache merges only after commit`() = runBlocking {
        val empty = JsonObject(emptyMap())
        val local = Manga.create().copy(
            id = 1L,
            favoriteAt = Instant.fromEpochMilliseconds(1L),
            title = "Title",
            author = "user",
            memo = empty,
        )
        val liveMemo = SourceMetadata.mergeWork(
            buildJsonObject { put("liveUser", "keep") },
            SourceMetadata.Work(genres = listOf("old,raw")),
        )
        val patch = SourceMetadata.Work(authors = listOf(" A,B ", " A,B "), ratingOutOfFive = 0.0)
        val remote = SManga.create().apply {
            title = "Title"
            author = "source display"
            memo = SourceMetadata.mergeWork(empty, patch)
        }
        val repository = mockk<MangaRepository>()
        val cacheTransforms = mutableListOf<(Manga) -> Manga>()
        var committed: MangaUpdate? = null
        coEvery { repository.updateWithMemo(local.id, any()) } coAnswers {
            assertTrue(cacheTransforms.isEmpty())
            secondArg<(JsonObject) -> MangaUpdate?>().invoke(liveMemo).also { committed = it }
        }
        val preferences = libraryPreferences().also { every { it.updateMangaMetadata.get() } returns false }
        assertTrue(
            updateManga(repository).awaitUpdateFromSource(
                local,
                remote,
                false,
                mockk(relaxed = true),
                preferences,
                mockk(relaxed = true),
                onLibraryCacheUpdate = { _, transform -> cacheTransforms += transform },
            ),
        )
        assertEquals("user", committed!!.author)
        assertEquals(liveMemo["liveUser"], committed!!.memo!!["liveUser"])
        assertEquals(listOf("old,raw"), SourceMetadata.work(committed!!.memo!!)?.genres)
        assertEquals(0.0, SourceMetadata.work(committed!!.memo!!)?.ratingOutOfFive)
        val transform = cacheTransforms.single()
        assertEquals(empty, transform(local).memo) // Lean Library stays lean.
        val newerMemo = buildJsonObject { put("newerUser", "preserve") }
        val updated = transform(local.copy(memo = newerMemo, chapterFlags = 99L))
        assertEquals(newerMemo["newerUser"], updated.memo["newerUser"])
        assertEquals(patch, SourceMetadata.work(updated.memo))
        assertEquals(99L, updated.chapterFlags)
    }

    @Test
    fun `failed memo commit returns false without emitting a deferred cache update`() = runBlocking {
        val local = Manga.create().copy(id = 1L, favoriteAt = Instant.fromEpochMilliseconds(1L), title = "Title")
        val remote = SManga.create().apply { title = "Title" }
        val repository = mockk<MangaRepository>()
        coEvery { repository.updateWithMemo(local.id, any()) } returns null
        var cacheWrites = 0
        assertFalse(
            updateManga(repository).awaitUpdateFromSource(
                local,
                remote,
                false,
                mockk(relaxed = true),
                libraryPreferences(),
                mockk(relaxed = true),
                onLibraryCacheUpdate = { _, _ -> cacheWrites++ },
            ),
        )
        assertEquals(0, cacheWrites)
    }
}
