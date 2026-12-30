package tachiyomi.data.library

import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.library.model.LibraryAiRank
import tachiyomi.domain.library.repository.LibraryAiRepository

@Inject
@ContributesBinding(AppScope::class)
class LibraryAiRepositoryImpl(
    private val database: Database,
) : LibraryAiRepository {

    override suspend fun getRanks(wish: String): Map<Long, LibraryAiRank> =
        database.library_aiQueries.getRanks(wish, ::mapRank).awaitAsList().toMap()

    override fun getRanksAsFlow(wish: String): Flow<Map<Long, LibraryAiRank>> =
        database.library_aiQueries.getRanks(wish, ::mapRank).subscribeToList().map { it.toMap() }

    override fun getRankWishesAsFlow(): Flow<List<String>> =
        database.library_aiQueries.getRankWishes().subscribeToList()

    override suspend fun saveRanks(wish: String, ranks: Map<Long, LibraryAiRank>) {
        database.transaction {
            ranks.forEach { (mangaId, rank) ->
                database.library_aiQueries.upsertRank(mangaId, wish, rank.score.toLong(), rank.reason)
            }
        }
    }

    override suspend fun deleteRanks(wish: String) {
        database.library_aiQueries.deleteRanks(wish)
    }

    override suspend fun getMoods(): Map<Long, List<String>> =
        database.library_aiQueries.getMoods(::Pair).awaitAsList().groupBy({ it.first }, { it.second })

    override fun getMoodsAsFlow(): Flow<Map<Long, List<String>>> =
        database.library_aiQueries.getMoods(::Pair).subscribeToList()
            .map { moods -> moods.groupBy({ it.first }, { it.second }) }

    override suspend fun saveMoods(moods: Map<Long, List<String>>) {
        database.transaction {
            moods.forEach { (mangaId, names) ->
                database.library_aiQueries.deleteMoodsByMangaId(mangaId)
                names.forEach { database.library_aiQueries.insertMood(mangaId, it) }
            }
        }
    }

    override suspend fun deleteAllMoods() {
        database.library_aiQueries.deleteAllMoods()
    }

    private fun mapRank(mangaId: Long, score: Long, reason: String) = mangaId to LibraryAiRank(score.toInt(), reason)
}
