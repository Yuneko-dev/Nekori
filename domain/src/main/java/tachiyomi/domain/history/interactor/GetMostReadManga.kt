package tachiyomi.domain.history.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.history.repository.HistoryRepository

@Inject
class GetMostReadManga(
    private val repository: HistoryRepository,
) {
    suspend fun await(limit: Long = Long.MAX_VALUE) = repository.getMostReadManga(limit)
}
