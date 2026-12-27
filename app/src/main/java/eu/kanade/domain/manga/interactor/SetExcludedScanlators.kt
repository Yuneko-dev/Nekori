package eu.kanade.domain.manga.interactor

import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.Inject
import tachiyomi.data.Database
import tachiyomi.domain.manga.interactor.GetLibraryManga

@Inject
class SetExcludedScanlators(
    private val database: Database,
    private val library: GetLibraryManga,
) {

    suspend fun await(mangaId: Long, excludedScanlators: Set<String>) {
        val changed = database.transactionWithResult {
            val currentExcluded = database.excluded_scanlatorQueries
                .getExcludedScanlatorsByMangaId(mangaId)
                .awaitAsList()
                .toSet()
            if (currentExcluded == excludedScanlators) return@transactionWithResult false
            val toAdd = excludedScanlators.minus(currentExcluded)
            for (scanlator in toAdd) {
                database.excluded_scanlatorQueries.insert(mangaId, scanlator)
            }
            val toRemove = currentExcluded.minus(excludedScanlators)
            database.excluded_scanlatorQueries.remove(mangaId, toRemove)
            database.tsundoku_libraryQueries.refreshLastReadForManga(mangaId)
            true
        }
        if (changed) library.refreshFromDatabase()
    }
}
