package tachiyomi.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.interactor.RemoveChapters
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.MangaUpdate
import java.sql.SQLException
import kotlin.time.Instant
import tachiyomi.data.Chapter as SqlChapter
import tachiyomi.data.Manga as SqlManga

class LibraryCleanupSqlTest {
    @Test
    fun `checked chapter cleanup deletes requested chapters and resets aggregates without unfavoriting`() = runTest {
        Fixture.create().use { fixture ->
            listOf(1L, 2L, 3L).forEach { fixture.seedNovel(it) }
            val untouched = fixture.snapshot(3L)

            fixture.removeChapters.awaitByMangaIds(listOf(1L, 2L))

            for (id in listOf(1L, 2L)) {
                val snapshot = fixture.snapshot(id)
                assertTrue(snapshot.chapters.isEmpty())
                assertTrue(snapshot.manga.userFavoriteAt != null, "The checked worker phase precedes library removal")
                assertEquals(0L, snapshot.manga.isSyncing)
                assertEquals(0L, snapshot.manga.stateTotalCount)
                assertEquals(0L, snapshot.manga.stateReadCount)
                assertEquals(0L, snapshot.manga.stateBookmarkCount)
                assertEquals(0L, snapshot.manga.stateLatestUpload)
                assertEquals(0L, snapshot.manga.stateChapterFetchedAt)
            }
            assertEquals(untouched, fixture.snapshot(3L))
        }
    }

    @Test
    fun `SQL delete failure in a later chunk reaches the interactor and rolls back earlier chunks`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.seedNovel(901L)
            val before = listOf(fixture.snapshot(1L), fixture.snapshot(901L))
            fixture.execute(
                """
                CREATE TRIGGER refuse_chapter_cleanup BEFORE DELETE ON chapter
                WHEN old.manga_id = 901
                BEGIN SELECT RAISE(ABORT, 'test chapter cleanup refused'); END
                """.trimIndent(),
            )

            val failure = assertThrows<SQLException> {
                fixture.removeChapters.awaitByMangaIds((1L..901L).toList())
            }

            assertTrue(failure.message.orEmpty().contains("test chapter cleanup refused"))
            assertEquals(before, listOf(fixture.snapshot(1L), fixture.snapshot(901L)))
        }
    }

    @Test
    fun `aggregate reset failure cannot leave deleted chapters or syncing flags behind`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            val before = fixture.snapshot(1L)
            fixture.execute(
                """
                CREATE TRIGGER refuse_aggregate_reset BEFORE UPDATE OF state_total_count ON manga
                WHEN old.id = 1 AND new.state_total_count = 0
                BEGIN SELECT RAISE(ABORT, 'test aggregate reset refused'); END
                """.trimIndent(),
            )

            assertThrows<SQLException> { fixture.removeChapters.awaitByMangaIds(listOf(1L)) }

            assertEquals(before, fixture.snapshot(1L))
        }
    }

    @Test
    fun `chapter SQL cancellation propagates through repository and interactor with rollback`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            val before = fixture.snapshot(1L)
            val cancellation = CancellationException("cancel chapter SQL")
            fixture.failExecuteWhen({ it.contains("DELETE FROM chapter") }, cancellation)

            assertSame(
                cancellation,
                assertThrows<CancellationException> { fixture.removeChapters.awaitByMangaIds(listOf(1L)) },
            )

            assertEquals(before, fixture.snapshot(1L))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["descriptions", "genres", "descriptions-and-genres", "covers"])
    fun `each checked manga clear writer reports SQL refusal and preserves the original row`(phase: String) = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            val before = fixture.snapshot(1L)
            fixture.execute(
                """
                CREATE TRIGGER refuse_field_clear BEFORE UPDATE OF remote_description, remote_genre, remote_cover ON manga
                BEGIN SELECT RAISE(ABORT, 'test field clear refused'); END
                """.trimIndent(),
            )

            assertThrows<SQLException> {
                when (phase) {
                    "descriptions" -> fixture.mangas.clearDescriptionsForMangaIds(listOf(1L))
                    "genres" -> fixture.mangas.clearGenresForMangaIds(listOf(1L))
                    "descriptions-and-genres" -> fixture.mangas.clearDescriptionsAndGenresForMangaIds(listOf(1L))
                    "covers" -> fixture.mangas.clearCoversForMangaIds(listOf(1L), Instant.fromEpochMilliseconds(987L))
                    else -> error("Unknown cleanup phase")
                }
            }

            assertEquals(before, fixture.snapshot(1L))
        }
    }

    @Test
    fun `updateAll returns false for a refused unfavorite and rolls back preceding rows`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.seedNovel(2L)
            val before = listOf(fixture.snapshot(1L), fixture.snapshot(2L))
            fixture.execute(
                """
                CREATE TRIGGER refuse_unfavorite BEFORE UPDATE OF user_favorite_at ON manga
                WHEN old.id = 2 AND new.user_favorite_at IS NULL
                BEGIN SELECT RAISE(ABORT, 'test unfavorite refused'); END
                """.trimIndent(),
            )

            assertFalse(
                fixture.mangas.updateAll(
                    listOf(
                        MangaUpdate(1L) { favoriteAt = null },
                        MangaUpdate(2L) { favoriteAt = null },
                    ),
                ),
            )

            assertEquals(before, listOf(fixture.snapshot(1L), fixture.snapshot(2L)))
        }
    }

    @Test
    fun `updateAll propagates SQL cancellation instead of returning a completed failure`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            val before = fixture.snapshot(1L)
            val cancellation = CancellationException("cancel unfavorite SQL")
            fixture.failExecuteWhen(
                { it.contains("UPDATE manga") && it.contains("user_favorite_at =") },
                cancellation,
            )

            assertSame(
                cancellation,
                assertThrows<CancellationException> {
                    fixture.mangas.updateAll(listOf(MangaUpdate(1L) { favoriteAt = null }))
                },
            )

            assertEquals(before, fixture.snapshot(1L))
        }
    }

    @Test
    fun `singular schema retains all 6 cloud sync triggers and stamps epoch seconds on unfavorite`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            val triggers = fixture.queryStrings("SELECT name FROM sqlite_master WHERE type = 'trigger' ORDER BY name")
            assertTrue(
                triggers.containsAll(
                    listOf(
                        "update_manga_version",
                        "update_last_modified_at_mangas",
                        "update_last_favorited_at_mangas",
                        "update_chapter_and_manga_version",
                        "update_last_modified_at_chapters",
                        "insert_manga_category_update_version",
                    ),
                ),
            )

            assertTrue(fixture.mangas.updateAll(listOf(MangaUpdate(1L) { favoriteAt = null })))
            val syncRow = fixture.queryStrings(
                "SELECT version || '|' || last_modified_at || '|' || ifnull(favorite_modified_at, -1) " +
                    "FROM manga WHERE id = 1",
            ).single().split("|").map { it.toLong() }
            assertEquals(1L, syncRow[0])
            assertTrue(syncRow[1] in 1_000_000_000L..10_000_000_000L)
            assertTrue(syncRow[2] in 1_000_000_000L..10_000_000_000L)
        }
    }

    @Test
    fun `bulk chapter deletion resets last read only for the affected manga`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.seedNovel(2L)
            fixture.execute(
                "INSERT INTO history(manga_id,chapter_id,read_at,read_duration) " +
                    "VALUES (1,11,100,5),(2,21,150,3)",
            )
            fixture.removeChapters.awaitByMangaIds(listOf(1L))
            assertEquals(listOf("0", "150"), fixture.queryStrings("SELECT state_last_read FROM manga ORDER BY id"))
        }
    }

    @Test
    fun `bulk history reset and delete execute before reporting success`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.seedNovel(2L)
            fixture.execute(
                "INSERT INTO history(manga_id,chapter_id,read_at,read_duration) " +
                    "VALUES (1,11,100,5),(2,21,150,3)",
            )
            val history = HistoryRepositoryImpl(fixture.database)
            assertTrue(history.resetHistoryByMangaId(1L))
            assertEquals(listOf("0", "150"), fixture.queryStrings("SELECT state_last_read FROM manga ORDER BY id"))
            assertEquals(
                listOf("0|5", "150|3"),
                fixture.queryStrings(
                    "SELECT coalesce(read_at, 0) || '|' || read_duration FROM history ORDER BY manga_id",
                ),
            )
            assertTrue(history.deleteAllHistory())
            assertEquals(listOf("0", "0"), fixture.queryStrings("SELECT state_last_read FROM manga ORDER BY id"))
            assertEquals(listOf("0"), fixture.queryStrings("SELECT count(*) FROM history"))
        }
    }

    @Test
    fun `a refused history reset rolls back the aggregate reset`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.execute("INSERT INTO history(manga_id,chapter_id,read_at,read_duration) VALUES (1,11,100,5)")
            fixture.execute(
                "CREATE TRIGGER refuse_reset BEFORE UPDATE OF read_at ON history " +
                    "BEGIN SELECT RAISE(ABORT, 'refused'); END",
            )

            assertFalse(HistoryRepositoryImpl(fixture.database).resetHistoryByMangaId(1L))
            assertEquals(listOf("100"), fixture.queryStrings("SELECT state_last_read FROM manga"))
            assertEquals(listOf("100|5"), fixture.queryStrings("SELECT read_at || '|' || read_duration FROM history"))
        }
    }

    @Test
    fun `a refused history delete rolls back the aggregate reset`() = runTest {
        Fixture.create().use { fixture ->
            fixture.seedNovel(1L)
            fixture.execute("INSERT INTO history(manga_id,chapter_id,read_at,read_duration) VALUES (1,11,100,5)")
            fixture.execute(
                "CREATE TRIGGER refuse_delete BEFORE DELETE ON history " +
                    "BEGIN SELECT RAISE(ABORT, 'refused'); END",
            )

            assertFalse(HistoryRepositoryImpl(fixture.database).deleteAllHistory())
            assertEquals(listOf("100"), fixture.queryStrings("SELECT state_last_read FROM manga"))
            assertEquals(listOf("5"), fixture.queryStrings("SELECT read_duration FROM history"))
        }
    }

    private data class MangaRow(
        val id: Long,
        val userFavoriteAt: Long?,
        val isSyncing: Long,
        val stateTotalCount: Long,
        val stateReadCount: Long,
        val stateBookmarkCount: Long,
        val stateLatestUpload: Long,
        val stateChapterFetchedAt: Long,
        val stateCoverLastModified: Long?,
        val remoteDescription: String?,
        val remoteGenre: String?,
        val remoteCover: String?,
    )

    private data class Snapshot(val manga: MangaRow, val chapters: List<Chapter>)

    private class Fixture private constructor(val driver: TestSqlDriver, val database: Database) : AutoCloseable {
        private val chapters = ChapterRepositoryImpl(database)
        val removeChapters = RemoveChapters(chapters)
        val mangas = MangaRepositoryImpl(database)

        suspend fun seedNovel(id: Long) {
            execute(
                """
                INSERT INTO manga (
                    id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                    remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                    state_chapter_fetch_interval, state_cover_last_modified, state_initialized,
                    state_is_novel, remote_description, remote_genre, remote_cover
                ) VALUES (
                    $id, 72, 'raw//$id#identity', 'Novel $id', 0, 0,
                    X'7b7d', 1, '', 0, 0,
                    0, 123, 1,
                    1, 'Description', 'Tag', 'https://example.test/cover'
                )
                """.trimIndent(),
            )
            for (index in 1L..2L) {
                execute(
                    """
                    INSERT INTO chapter (
                        id, manga_id, remote_url, remote_name, user_read, user_bookmark, user_last_page_read,
                        remote_chapter_number, remote_order, state_date_fetch, remote_date_upload, remote_memo
                    ) VALUES (
                        ${id * 10 + index}, $id, 'raw//$id/$index#identity', 'Chapter $index',
                        ${if (index == 1L) 1 else 0}, ${if (index == 1L) 1 else 0}, 0,
                        $index, $index, ${100 + index}, ${200 + index}, X'7b7d'
                    )
                    """.trimIndent(),
                )
            }
        }

        suspend fun snapshot(id: Long): Snapshot {
            val row = driver.executeQuery(
                identifier = null,
                sql = """
                    SELECT
                        id, user_favorite_at, is_syncing, state_total_count, state_read_count,
                        state_bookmark_count, state_latest_upload, state_chapter_fetched_at,
                        state_cover_last_modified, remote_description, remote_genre, remote_cover
                    FROM manga
                    WHERE id = ?
                """.trimIndent(),
                mapper = { cursor ->
                    check(cursor.next().value) { "Missing manga row $id" }
                    QueryResult.Value(
                        MangaRow(
                            id = cursor.getLong(0)!!,
                            userFavoriteAt = cursor.getLong(1),
                            isSyncing = cursor.getLong(2)!!,
                            stateTotalCount = cursor.getLong(3)!!,
                            stateReadCount = cursor.getLong(4)!!,
                            stateBookmarkCount = cursor.getLong(5)!!,
                            stateLatestUpload = cursor.getLong(6)!!,
                            stateChapterFetchedAt = cursor.getLong(7)!!,
                            stateCoverLastModified = cursor.getLong(8),
                            remoteDescription = cursor.getString(9),
                            remoteGenre = cursor.getString(10),
                            remoteCover = cursor.getString(11),
                        ),
                    )
                },
                parameters = 1,
                binders = { bindLong(0, id) },
            ).await()
            return Snapshot(
                row,
                chapters.getChapterByMangaId(id, applyScanlatorFilter = false).sortedBy { it.id },
            )
        }

        suspend fun execute(sql: String) {
            driver.execute(null, sql, 0).await()
        }

        suspend fun queryStrings(sql: String): List<String> = driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                QueryResult.Value(
                    buildList {
                        while (cursor.next().value) {
                            add(cursor.getString(0) ?: "")
                        }
                    },
                )
            },
            parameters = 0,
        ).await()

        fun failExecuteWhen(predicate: (String) -> Boolean, failure: Throwable) {
            driver.failExecuteWhen(predicate, failure)
        }

        override fun close() = driver.close()

        companion object {
            suspend fun create(): Fixture {
                // Keep real JDBC SQL and transactions; the wrapper injects cancellation at the driver's
                // actual execute boundary without mocking SQLDelight's generic execute method.
                val driver = TestSqlDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
                try {
                    Database.Schema.create(driver).await()
                    driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                    return Fixture(
                        driver,
                        Database(
                            driver,
                            historyAdapter = History.Adapter(read_atAdapter = InstantColumnAdapter),
                            mangaAdapter = SqlManga.Adapter(
                                remote_genreAdapter = StringListColumnAdapter,
                                remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                                remote_memoAdapter = MemoColumnAdapter,
                                remote_alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                                user_favorite_atAdapter = InstantColumnAdapter,
                                state_chapter_last_updateAdapter = InstantColumnAdapter,
                                state_chapter_next_updateAdapter = InstantColumnAdapter,
                                state_cover_last_modifiedAdapter = InstantColumnAdapter,
                            ),
                            chapterAdapter = SqlChapter.Adapter(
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

    private class TestSqlDriver(private val delegate: JdbcSqliteDriver) : SqlDriver by delegate {
        private var executeFailure: ((String) -> Throwable?)? = null

        fun failExecuteWhen(predicate: (String) -> Boolean, failure: Throwable) {
            executeFailure = { sql -> failure.takeIf { predicate(sql) } }
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            executeFailure?.invoke(sql)?.let { throw it }
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }
}
