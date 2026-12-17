package eu.kanade.tachiyomi.ui.manga

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.translation.TranslationDeletionTestFixture
import tachiyomi.data.translation.translationChapterFileBase
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.model.TranslationProgress
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.io.IOException

class MangaTranslationDeletionTest {
    @TempDir
    lateinit var filesDir: File

    private lateinit var fixture: Fixture

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { any<Context>().stringResource(any<StringResource>()) } returns "Clearing failed"
        fixture = Fixture(filesDir)
    }

    @AfterEach
    fun tearDown() = runBlocking {
        try {
            if (::fixture.isInitialized) fixture.close()
        } finally {
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `provider delete false is contained by the real NovelInfo action and keeps its badge`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.storage.addFile("en", fixture.base(fixture.first) + ".previous", rejectDeletion = true)

        val action = fixture.delete(listOf(fixture.first))

        assertFalse(action.isCancelled)
        assertEquals(listOf("Clearing failed"), fixture.messages)
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
        assertTrue(fixture.actualRepository.hasTranslation(fixture.locator(fixture.first), "en"))
    }

    @Test
    fun `partial deletion reconciles selected badges and preserves other rows`() = runBlocking {
        val deleted = fixture.addCanonical(fixture.first)
        val retained = fixture.addCanonical(fixture.second).apply { rejectDeletion = true }

        val action = fixture.delete(listOf(fixture.first, fixture.second))

        assertFalse(action.isCancelled)
        assertFalse(deleted.present)
        assertTrue(retained.present)
        assertEquals(mapOf(1L to false, 2L to true, 3L to true), fixture.badges())
        assertEquals(listOf("Clearing failed"), fixture.messages)
    }

    @Test
    fun `later language failure reconciles the displayed language and reports an error`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.addCanonical(fixture.first, "vi")
        fixture.storage.addFile("vi", fixture.base(fixture.first) + ".previous", rejectDeletion = true)

        val action = fixture.delete(listOf(fixture.first))

        assertFalse(action.isCancelled)
        assertEquals(mapOf(1L to false, 2L to true, 3L to true), fixture.badges())
        assertEquals(listOf("Clearing failed"), fixture.messages)
        assertTrue(fixture.actualRepository.hasTranslation(fixture.locator(fixture.first), "vi"))
    }

    @Test
    fun `unknown reconciliation retains known badges after partial deletion`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.addCanonical(fixture.second).rejectDeletion = true
        fixture.afterDelete = { fixture.storage.language("en").nullListing = true }

        val action = fixture.delete(listOf(fixture.first, fixture.second))

        assertFalse(action.isCancelled)
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
        assertEquals(listOf("Clearing failed"), fixture.messages)
    }

    @Test
    fun `unknown reconciliation after successful deletion does not silently clear the badge`() = runBlocking {
        val file = fixture.addCanonical(fixture.first)
        fixture.afterDelete = { fixture.storage.source.nullListing = true }

        val action = fixture.delete(listOf(fixture.first))

        assertFalse(action.isCancelled)
        assertFalse(file.present)
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
        assertEquals(listOf("Clearing failed"), fixture.messages)
    }

    @Test
    fun `successful deletion clears only the selected badge without showing an error`() = runBlocking {
        fixture.addCanonical(fixture.first)

        val action = fixture.delete(listOf(fixture.first))

        assertFalse(action.isCancelled)
        assertEquals(mapOf(1L to false, 2L to true, 3L to true), fixture.badges())
        assertTrue(fixture.messages.isEmpty())
    }

    @Test
    fun `ordinary IO failure is reported without cancelling the action`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.deletionFailure = IOException("provider disconnected")

        val action = fixture.delete(listOf(fixture.first))

        assertFalse(action.isCancelled)
        assertEquals(listOf("Clearing failed"), fixture.messages)
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
    }

    @Test
    fun `whole novel removal contains checked deletion failure and reconciles its badges`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.storage.addFile("en", fixture.base(fixture.first) + ".previous", rejectDeletion = true)

        val action = fixture.delete(wholeNovel = true)

        assertFalse(action.isCancelled)
        assertEquals(listOf("Clearing failed"), fixture.messages)
        assertEquals(mapOf(1L to true, 2L to false, 3L to false), fixture.badges())
    }

    @Test
    fun `whole novel removal also preserves badges when reconciliation is unknown`() = runBlocking {
        fixture.addCanonical(fixture.first)
        fixture.storage.addFile("en", fixture.base(fixture.first) + ".previous", rejectDeletion = true)
        fixture.afterDelete = { fixture.storage.novel.nullListing = true }

        val action = fixture.delete(wholeNovel = true)

        assertFalse(action.isCancelled)
        assertEquals(listOf("Clearing failed"), fixture.messages)
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
    }

    @Test
    fun `cancellation propagates without an error snackbar or falsely cleared badge`() = runBlocking {
        fixture.deletionFailure = CancellationException("cancel action")

        val action = fixture.delete(listOf(fixture.first))

        assertTrue(action.isCancelled)
        assertTrue(fixture.messages.isEmpty())
        assertEquals(mapOf(1L to true, 2L to true, 3L to true), fixture.badges())
        coVerify(exactly = 0) { fixture.repository.filterTranslatedChapters(any(), any(), any(), any()) }
    }

    private class Fixture(filesDir: File) {
        val storage = TranslationDeletionTestFixture(filesDir, listOf("en", "vi"))
        val actualRepository = storage.repository()
        val repository = mockk<TranslatedChapterRepository>()
        val first = chapter(1, "First")
        val second = chapter(2, "Second")
        private val third = chapter(3, "Third")
        private val manga = Manga.create().copy(id = 10, source = 20, title = "Novel", isNovel = true)
        val messages = mutableListOf<String>()
        var deletionFailure: Exception? = null
        var afterDelete: () -> Unit = {}
        private val deletionStarted = CompletableDeferred<Unit>()
        private val releaseDeletion = CompletableDeferred<Unit>()
        private val store = ViewModelStore()
        private val model: MangaViewModel
        private val parent: Job

        init {
            val preferences = InMemoryPreferenceStore()
            val source = mockk<Source>()
            every { source.toString() } returns "Source"
            val sources = mockk<SourceManager> { every { getOrStub(manga.source) } returns source }
            val mangaAndChapters = mockk<GetMangaWithChapters>()
            coEvery { mangaAndChapters.subscribe(any(), any()) } returns emptyFlow()
            // Keep unrelated initialization suspended; install a normal Success snapshot below.
            coEvery { mangaAndChapters.awaitManga(any()) } coAnswers { awaitCancellation() }
            coEvery { mangaAndChapters.awaitChapters(any(), any()) } returns emptyList()
            val available = mockk<GetAvailableScanlators>()
            every { available.subscribe(any()) } returns emptyFlow()
            coEvery { available.await(any()) } returns emptySet()
            val excluded = mockk<GetExcludedScanlators>()
            every { excluded.subscribe(any()) } returns emptyFlow()
            coEvery { excluded.await(any()) } returns emptySet()
            val categories = mockk<GetCategories>()
            every { categories.subscribe(any<Long>()) } returns emptyFlow()
            coEvery { categories.await(any<Long>()) } returns emptyList()
            val structure = mockk<NovelStructureRepository>()
            coEvery { structure.get(any()) } returns null
            val downloads = mockk<DownloadManager>()
            every { downloads.statusFlow() } returns emptyFlow()
            every { downloads.progressFlow() } returns emptyFlow()
            every { downloads.queueState } returns MutableStateFlow<List<Download>>(emptyList())
            val cache = mockk<DownloadCache> { every { changes } returns MutableSharedFlow<Unit>() }
            val service = mockk<TranslationService>()
            every { service.progressState } returns MutableStateFlow(TranslationProgress(0, 0, null, 0f, false, false))
            every { service.getLastTargetLanguage() } returns "en"
            val snackbar = mockk<SnackbarHostState>()
            coEvery { snackbar.showSnackbar(any<String>(), any(), any(), any()) } coAnswers {
                messages += firstArg<String>()
                SnackbarResult.Dismissed
            }
            coEvery { repository.filterTranslatedChapters(any(), any(), any(), any()) } coAnswers {
                actualRepository.filterTranslatedChapters(firstArg(), secondArg(), thirdArg(), arg(3))
            }
            coEvery { repository.deleteAllForChapters(any(), any(), any()) } coAnswers {
                deleteFromStorage {
                    actualRepository.deleteAllForChapters(firstArg(), secondArg(), thirdArg())
                }
            }
            coEvery { repository.deleteAllForManga(any(), any()) } coAnswers {
                deleteFromStorage {
                    actualRepository.deleteAllForManga(firstArg(), secondArg())
                }
            }
            model = MangaViewModel(
                context = storage.context,
                mangaId = manga.id,
                isFromSource = false,
                basePreferences = BasePreferences(preferences),
                libraryPreferences = LibraryPreferences(preferences),
                trackPreferences = TrackPreferences(preferences),
                readerPreferences = ReaderPreferences(preferences),
                trackerManager = mockk(),
                trackChapter = mockk(),
                downloadManager = downloads,
                downloadCache = cache,
                getMangaAndChapters = mangaAndChapters,
                getDuplicateLibraryManga = mockk(),
                findDuplicateNovels = mockk(),
                getAvailableScanlators = available,
                getExcludedScanlators = excluded,
                setExcludedScanlators = mockk(),
                setMangaChapterFlags = mockk(),
                setMangaDefaultChapterFlags = mockk(),
                setReadStatus = mockk(),
                updateChapter = mockk(),
                removeChapters = mockk(),
                updateManga = mockk(),
                setCustomMangaInfo = mockk(),
                updateMangaNotes = mockk(),
                getCategories = categories,
                getTracks = mockk(),
                setMangaCategories = mockk(),
                storageManager = mockk(),
                mangaRepository = mockk(),
                sourceManager = sources,
                filterChaptersForDownload = mockk(),
                translatedChapterRepository = repository,
                translationService = service,
                translationPreferences = TranslationPreferences(preferences),
                getLibraryManga = mockk(relaxed = true),
                updateMangaFromRemote = mockk(),
                syncChaptersWithSource = mockk(),
                novelStructureRepository = structure,
                snackbarHostState = snackbar,
                refreshTracks = mockk(),
                downloadProvider = mockk(),
                coverCache = mockk(),
                pluginWorkflowSessions = mockk(),
                quoteManager = mockk(),
                appScope = mockk(relaxed = true),
            )
            store.put("manga", model)
            parent = checkNotNull(model.viewModelScope.coroutineContext[Job])
            @Suppress("UNCHECKED_CAST")
            val state = MangaViewModel::class.java.getDeclaredField("state").apply { isAccessible = true }
                .get(model) as MutableStateFlow<MangaViewModel.State>
            state.value = MangaViewModel.State.Success(
                manga = manga,
                source = source,
                isFromSource = false,
                chapters = listOf(first, second, third).map {
                    ChapterList.Item(it, Download.State.NOT_DOWNLOADED, hasTranslation = true)
                },
                availableScanlators = emptySet(),
                excludedScanlators = emptySet(),
                isNovel = true,
            )
        }

        fun locator(chapter: Chapter) = TranslationLocator("Source", "Novel", chapter.name, chapter.url)

        fun base(chapter: Chapter) = translationChapterFileBase(locator(chapter))

        fun addCanonical(chapter: Chapter, language: String = "en") = storage.addFile(language, base(chapter) + ".html")

        fun badges(): Map<Long, Boolean> = (model.state.value as MangaViewModel.State.Success)
            .chapters.associate { it.id to it.hasTranslation }

        private suspend fun deleteFromStorage(delete: suspend () -> Unit) {
            deletionStarted.complete(Unit)
            releaseDeletion.await()
            try {
                deletionFailure?.let { throw it }
                delete()
            } finally {
                afterDelete()
            }
        }

        suspend fun delete(chapters: List<Chapter> = emptyList(), wholeNovel: Boolean = false): Job {
            val existing = parent.children.toSet()
            if (wholeNovel) {
                model.removeManga(
                    removeFromLibrary = false,
                    deleteDownloads = false,
                    clearChaptersFromDb = false,
                    deleteTranslations = true,
                    clearCovers = false,
                    clearDescriptions = false,
                    clearTags = false,
                    deleteLocalNovel = false,
                )
            } else {
                model.deleteTranslations(chapters)
            }
            withTimeout(10_000) { deletionStarted.await() }
            // The gate holds the actual production action until its Job can be joined positively.
            val action = parent.children.single { it !in existing }
            releaseDeletion.complete(Unit)
            withTimeout(10_000) { action.join() }
            return action
        }

        suspend fun close() {
            releaseDeletion.complete(Unit)
            store.clear()
            withTimeout(10_000) { parent.cancelAndJoin() }
        }

        private fun chapter(id: Long, name: String) = Chapter.create().copy(
            id = id,
            mangaId = 10,
            name = name,
            url = "/chapter/$id#raw",
        )
    }
}
