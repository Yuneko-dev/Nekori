@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.data.backup.restore.restorers

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.mockk.coEvery
import io.mockk.mockk
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.Chapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.track.interactor.GetTracks

internal class CategoryRestoreSqlFixture private constructor(
    private val driver: JdbcSqliteDriver,
    val database: Database,
) : AutoCloseable {
    val categories = CategoryRepositoryImpl(database)
    val getCategories = GetCategories(categories)
    val categoryRestorer = CategoriesRestorer(database, getCategories, LibraryPreferences(InMemoryPreferenceStore()))
    private val chapters = GetChaptersByMangaId(ChapterRepositoryImpl(database))
    private val tracks = mockk<GetTracks>().apply { coEvery { await(any()) } returns emptyList() }
    private val mangaRestorer = MangaRestorer(
        database = database,
        getCategories = getCategories,
        getMangaByUrlAndSourceId = GetMangaByUrlAndSourceId(MangaRepositoryImpl(database)),
        getChaptersByMangaId = chapters,
        updateManga = mockk(relaxed = true),
        getTracks = tracks,
        insertTrack = mockk(relaxed = true),
        novelStructureRepository = mockk(relaxed = true),
        fetchInterval = FetchInterval(chapters),
    )

    suspend fun seedCategory(name: String, type: Int, order: Long = 7, flags: Long = 39): Category {
        database.categoryQueries.insert(name, flags, type.toLong())
        val id = database.categoryQueries.selectLastInsertedRowId().awaitAsOne()
        database.categoryQueries.updateOrder(order = order, id = id)
        return categories.get(id)!!
    }

    suspend fun restoreNovel(path: String, orders: List<Long>, definitions: List<BackupCategory>): Long =
        mangaRestorer.restore(
            BackupManga(source = 91, url = path, title = "Novel $path", isNovel = true, categories = orders),
            definitions,
        )

    suspend fun userCategories() = getCategories.await().filter { it.id != 0L }

    suspend fun pairs() = categories.getAllMangaCategoryPairs().sortedWith(compareBy({ it.first }, { it.second }))

    override fun close() = driver.close()

    companion object {
        suspend fun create(): CategoryRestoreSqlFixture {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            try {
                Database.Schema.create(driver).await()
                driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                return CategoryRestoreSqlFixture(
                    driver,
                    Database(
                        driver,
                        historyAdapter = History.Adapter(read_atAdapter = InstantColumnAdapter),
                        mangaAdapter = Manga.Adapter(
                            remote_genreAdapter = StringListColumnAdapter,
                            remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                            remote_memoAdapter = MemoColumnAdapter,
                            remote_alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                            user_favorite_atAdapter = InstantColumnAdapter,
                            state_chapter_last_updateAdapter = InstantColumnAdapter,
                            state_chapter_next_updateAdapter = InstantColumnAdapter,
                            state_cover_last_modifiedAdapter = InstantColumnAdapter,
                        ),
                        chapterAdapter = Chapter.Adapter(
                            remote_date_uploadAdapter = InstantColumnAdapter,
                            remote_memoAdapter = MemoColumnAdapter,
                            user_last_page_readAdapter = IntColumnAdapter,
                            state_date_fetchAdapter = InstantColumnAdapter,
                            remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
                        ),
                        manga_trackAdapter = Manga_track.Adapter(
                            start_dateAdapter = InstantColumnAdapter,
                            finish_dateAdapter = InstantColumnAdapter,
                        ),
                    ),
                )
            } catch (error: Throwable) {
                driver.close()
                throw error
            }
        }
    }
}
