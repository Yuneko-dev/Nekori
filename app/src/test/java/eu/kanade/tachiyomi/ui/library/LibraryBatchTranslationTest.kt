package eu.kanade.tachiyomi.ui.library

import android.content.Context
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.ReactivePreferenceStore
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.util.system.toast
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.repository.LibraryAiRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.novel.TDMR

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryBatchTranslationTest {
    @Test
    fun `rejected mixed work and empty queue keep selection with feedback, admission clears it`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = mockk<Context>()
        val store = ReactivePreferenceStore()
        val prefs = LibraryPreferences(store)
        prefs.downloadBadge.set(false)
        prefs.languageBadge.set(false)
        val translationPrefs = TranslationPreferences(store)
        translationPrefs.translationEnabled().set(true)
        val category = Category(id = 1, name = "Test", order = 0, flags = 0)
        val manga = Manga.create().copy(source = 77, id = 1, title = "Book", isNovel = true)
        val row = LibraryManga(manga, listOf(category.id), 1, 0, 0, null, null, null)
        val getLibrary = mockk<GetLibraryManga>(relaxed = true) {
            every { subscribe() } returns flowOf(listOf(row))
            every { isLoading() } returns flowOf(false)
        }
        val categories = mockk<GetCategories> { every { subscribe() } returns flowOf(listOf(category)) }
        val cache = mockk<DownloadCache> { every { changes } returns MutableSharedFlow<Unit>() }
        val trackers = mockk<TrackerManager> { every { loggedInTrackersFlow() } returns flowOf(emptyList()) }
        val mixed = mockk<JsSource>(relaxed = true) { every { defaultContentType } returns "mixed" }
        val sources = mockk<SourceManager>(relaxed = true) { every { get(77) } returns mixed }
        val chapters = mockk<GetChaptersByMangaId> { coEvery { await(1) } returns listOf(Chapter.create()) }
        val libraryAi = mockk<LibraryAiRepository> { every { getMoodsAsFlow() } returns flowOf(emptyMap()) }
        var workType = "image"
        val repository = mockk<MangaRepository> {
            coEvery { getMangasByIds(listOf(1L)) } answers {
                listOf(
                    manga.copy(
                        memo = Json.parseToJsonElement(
                            """{"nekori.source.work.v1":{"contentType":"$workType"}}""",
                        ).jsonObject,
                    ),
                )
            }
        }
        var admitted = 0
        val translations = mockk<TranslationService> {
            every { enqueueAll(any(), any(), any(), any()) } answers { admitted }
        }
        val notices = mutableListOf<StringResource>()
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkObject(TranslationJob.Companion)
        every { context.toast(capture(notices), any(), any()) } returns mockk()
        every { TranslationJob.start(context) } returns Unit
        var model: LibraryViewModel? = null
        try {
            val vm = LibraryViewModel(
                context, getLibrary, categories, mockk(relaxed = true), mockk(), chapters, mockk(), mockk(), mockk(),
                mockk(), mockk(), mockk(), mockk(), BasePreferences(store), prefs, mockk(), sources,
                SourcePreferences(store), mockk(relaxed = true), cache, trackers, mockk(), translationPrefs,
                translations, repository, libraryAi,
            )
            model = vm
            withTimeout(10_000) { vm.state.first { row.id in it.libraryData.favoritesById } }
            vm.toggleSelection(category, row)
            suspend fun translate() {
                val job = vm.viewModelScope.coroutineContext.job
                val observers = job.children.toSet()
                vm.translateSelectedNovels()
                withTimeout(10_000) { job.children.filterNot { it in observers }.forEach { it.join() } }
            }
            translate()
            assertEquals(setOf(row.id), vm.state.value.selection)
            assertEquals(listOf(TDMR.strings.library_translate_no_novels), notices)
            workType = "novel"
            translate()
            assertEquals(setOf(row.id), vm.state.value.selection)
            assertEquals(TDMR.strings.library_translate_nothing_added, notices.last())
            verify(exactly = 0) { TranslationJob.start(context) }
            admitted = 1
            translate()
            assertEquals(emptySet<Long>(), vm.state.value.selection)
            verify(exactly = 1) { TranslationJob.start(context) }
        } finally {
            model?.viewModelScope?.cancel()
            unmockkObject(TranslationJob.Companion)
            unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
            Dispatchers.resetMain()
        }
    }
}
