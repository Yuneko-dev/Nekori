package tachiyomi.domain.history.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.history.repository.ReadingSessionRepository

@Inject
class GetReadingSessions(
    private val repository: ReadingSessionRepository,
) {
    suspend fun await(fromInclusive: Long, untilExclusive: Long) =
        repository.getBetween(fromInclusive, untilExclusive)

    suspend fun awaitOldestStartedAt() = repository.getOldestStartedAt()
}
