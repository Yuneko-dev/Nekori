package tachiyomi.domain.library.repository

import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.library.model.LibraryAiRank

/** Rankings and moods the AI library sorting found, each keyed by manga id. */
interface LibraryAiRepository {

    suspend fun getRanks(wish: String): Map<Long, LibraryAiRank>

    fun getRanksAsFlow(wish: String): Flow<Map<Long, LibraryAiRank>>

    /** The wishes there are rankings for, the latest first. */
    fun getRankWishesAsFlow(): Flow<List<String>>

    suspend fun saveRanks(wish: String, ranks: Map<Long, LibraryAiRank>)

    suspend fun deleteRanks(wish: String)

    suspend fun getMoods(): Map<Long, List<String>>

    fun getMoodsAsFlow(): Flow<Map<Long, List<String>>>

    /** Replaces the moods of the novels in [moods] and leaves all others as they are. */
    suspend fun saveMoods(moods: Map<Long, List<String>>)

    suspend fun deleteAllMoods()
}
