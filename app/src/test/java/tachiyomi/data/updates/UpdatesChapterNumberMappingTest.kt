package tachiyomi.data.updates

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
import kotlin.time.Instant

class UpdatesChapterNumberMappingTest {

    @ParameterizedTest
    @ValueSource(strings = ["", " \t\n", "Source title"])
    fun `both update queries and repository mapper preserve raw name number and path`(name: String) = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            Database.Schema.create(driver).await()
            driver.execute(
                null,
                """
                INSERT INTO manga (
                    id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                    remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                    state_chapter_fetch_interval, state_cover_last_modified, state_initialized, state_is_novel
                ) VALUES (1, 91, 'novel//raw#path', 'Novel', 0, 0, X'7b7d', 0, '', 0, 0, 0, 0, 1, 1)
                """.trimIndent(),
                0,
            ).await()
            val path = "chapter//raw#path/"
            driver.execute(
                null,
                """
                INSERT INTO chapter (
                    id, manga_id, remote_url, remote_name, user_read, user_bookmark, user_last_page_read,
                    remote_chapter_number, remote_order, remote_memo, state_date_fetch, remote_date_upload
                ) VALUES (7, 1, ?, ?, 0, 0, 13, ?, 0, X'7b7d', 100, 50)
                """.trimIndent(),
                3,
            ) {
                bindString(0, path)
                bindString(1, name)
                bindDouble(2, 12.125)
            }.await()
            val database = Database(
                driver = driver,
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
            )
            val repository = UpdatesRepositoryImpl(database)
            val results = listOf(
                repository.awaitWithRead(
                    read = false,
                    after = Instant.fromEpochMilliseconds(0),
                    limit = 10,
                    offset = 0,
                ).single(),
                repository.subscribeWithRead(
                    read = false,
                    after = Instant.fromEpochMilliseconds(0),
                    limit = 10,
                    offset = 0,
                ).first().single(),
                repository.subscribeAll(
                    after = Instant.fromEpochMilliseconds(0),
                    limit = 10,
                    offset = 0,
                    unread = null,
                    started = null,
                    bookmarked = null,
                    hideExcludedScanlators = true,
                    includedCategories = emptyList(),
                    excludedCategories = emptyList(),
                ).first().single(),
            )

            results.forEach { update ->
                assertEquals(name, update.chapterName)
                assertEquals(12.125, update.chapterNumber)
                assertEquals(path, update.chapterUrl)
                assertEquals(7L, update.chapterId)
                assertEquals(91L, update.sourceId)
                assertEquals(13, update.lastPageRead)
                assertEquals(Instant.fromEpochMilliseconds(100L), update.dateFetch)
            }
        }
    }
}
