package tachiyomi.domain.history.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.interactor.GetLibraryManga

@Inject
class RemoveHistory(
    private val repository: HistoryRepository,
    private val library: GetLibraryManga,
) {

    suspend fun awaitAll(): Boolean {
        if (!repository.deleteAllHistory()) return false
        library.refreshFromDatabase()
        return true
    }

    suspend fun await(history: HistoryWithRelations) {
        if (repository.resetHistory(history.id)) library.refreshFromDatabase()
    }

    suspend fun await(mangaId: Long) {
        if (repository.resetHistoryByMangaId(mangaId)) library.refreshFromDatabase()
    }
}
