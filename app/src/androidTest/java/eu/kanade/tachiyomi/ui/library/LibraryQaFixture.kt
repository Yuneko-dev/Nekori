package eu.kanade.tachiyomi.ui.library

import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.source.awaitInitialized
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import org.junit.Assume.assumeTrue
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Clock

/** Only use synthetic favorites in the separate empty QA application's database. */
internal class LibraryQaFixture {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val graph by lazy { context.appGraph }
    private val ids = mutableListOf<Long>()

    suspend fun requireEmptyQa() {
        assumeTrue(context.packageName == "app.yuneko.nekori.dev.upstreamqa")
        check(graph.sourceManager.awaitInitialized())
        check(graph.getLibraryManga.awaitForUpdate().isEmpty())
    }

    suspend fun insert(manga: Manga): Manga {
        val row = graph.mangaRepository.insertNetworkManga(listOf(manga.copy(favoriteAt = Clock.System.now()))).single()
        ids += row.id
        return row
    }

    suspend fun clean() {
        ids.forEach { graph.database.mangaQueries.deleteById(it) }
        graph.getLibraryManga.refreshForced()
    }

    fun library(
        sources: SourceManager = graph.sourceManager,
        mangas: MangaRepository = graph.mangaRepository,
    ) = LibraryViewModel(
        context, graph.getLibraryManga, graph.getCategories, graph.getTracksPerManga, graph.getNextChapters,
        graph.getChaptersByMangaId, graph.getBookmarkedChaptersByMangaId, graph.setReadStatus, graph.updateManga,
        graph.setMangaCategories, graph.searchChapterNames, graph.searchMangaMetadata, graph.getManga,
        graph.basePreferences, graph.libraryPreferences, graph.coverCache, sources, graph.sourcePreferences,
        graph.downloadManager, graph.downloadCache, graph.trackerManager, graph.translatedChapterRepository,
        graph.translationPreferences, graph.translationService, mangas, graph.libraryAiRepository,
        LibraryViewModel.LibraryType.All,
    )

    suspend fun expectVisible(vm: LibraryViewModel, vararg expected: Long) = withTimeout(10_000) {
        vm.state.first { state ->
            state.libraryData.isInitialized &&
                state.libraryData.favoritesById.keys == expected.toSet()
        }
    }
}
