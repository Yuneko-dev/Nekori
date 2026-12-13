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
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.interactor.RemoveChapters
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.MangaUpdate
import java.sql.SQLException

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
                assertTrue(snapshot.manga.favorite, "The checked worker phase precedes library removal")
                assertEquals(0L, snapshot.manga.is_syncing)
                assertEquals(0L, snapshot.manga.total_count)
                assertEquals(0L, snapshot.manga.read_count)
                assertEquals(0L, snapshot.manga.bookmark_count)
                assertEquals(0L, snapshot.manga.latest_upload)
                assertEquals(0L, snapshot.manga.chapter_fetched_at)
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
                CREATE TRIGGER refuse_chapter_cleanup BEFORE DELETE ON chapters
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
                CREATE TRIGGER refuse_aggregate_reset BEFORE UPDATE OF total_count ON mangas
                WHEN old._id = 1 AND new.total_count = 0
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
            fixture.failExecuteWhen({ it.contains("DELETE FROM chapters") }, cancellation)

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
                CREATE TRIGGER refuse_field_clear BEFORE UPDATE OF description, genre, thumbnail_url ON mangas
                BEGIN SELECT RAISE(ABORT, 'test field clear refused'); END
                """.trimIndent(),
            )

            assertThrows<SQLException> {
                when (phase) {
                    "descriptions" -> fixture.mangas.clearDescriptionsForMangaIds(listOf(1L))
                    "genres" -> fixture.mangas.clearGenresForMangaIds(listOf(1L))
                    "descriptions-and-genres" -> fixture.mangas.clearDescriptionsAndGenresForMangaIds(listOf(1L))
                    "covers" -> fixture.mangas.clearCoversForMangaIds(listOf(1L), 987L)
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
                CREATE TRIGGER refuse_unfavorite BEFORE UPDATE OF favorite ON mangas
                WHEN old._id = 2 AND new.favorite = 0
                BEGIN SELECT RAISE(ABORT, 'test unfavorite refused'); END
                """.trimIndent(),
            )

            assertFalse(
                fixture.mangas.updateAll(listOf(MangaUpdate(1L, favorite = false), MangaUpdate(2L, favorite = false))),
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
                { it.contains("UPDATE mangas") && it.contains("favorite = coalesce") },
                cancellation,
            )

            assertSame(
                cancellation,
                assertThrows<CancellationException> {
                    fixture.mangas.updateAll(listOf(MangaUpdate(1L, favorite = false)))
                },
            )

            assertEquals(before, fixture.snapshot(1L))
        }
    }

    private data class Snapshot(val manga: Mangas, val chapters: List<Chapter>)

    private class Fixture private constructor(val driver: TestSqlDriver, val database: Database) : AutoCloseable {
        private val chapters = ChapterRepositoryImpl(database)
        val removeChapters = RemoveChapters(chapters)
        val mangas = MangaRepositoryImpl(database)

        suspend fun seedNovel(id: Long) {
            execute(
                """
                INSERT INTO mangas (
                    _id, source, url, title, status, favorite, initialized, viewer, chapter_flags,
                    cover_last_modified, date_added, is_novel, description, genre, thumbnail_url, memo
                ) VALUES (
                    $id, 72, 'raw//$id#identity', 'Novel $id', 0, 1, 1, 0, 0,
                    123, 0, 1, 'Description', 'Tag', 'https://example.test/cover', X'7b7d'
                )
                """.trimIndent(),
            )
            for (index in 1L..2L) {
                execute(
                    """
                    INSERT INTO chapters (
                        _id, manga_id, url, name, read, bookmark, last_page_read,
                        chapter_number, source_order, date_fetch, date_upload, memo
                    ) VALUES (
                        ${id * 10 + index}, $id, 'raw//$id/$index#identity', 'Chapter $index',
                        ${if (index == 1L) 1 else 0}, ${if (index == 1L) 1 else 0}, 0,
                        $index, $index, ${100 + index}, ${200 + index}, X'7b7d'
                    )
                    """.trimIndent(),
                )
            }
        }

        suspend fun snapshot(id: Long) = Snapshot(
            database.mangasQueries.getMangaById(id).awaitAsOne(),
            chapters.getChapterByMangaId(id, applyScanlatorFilter = false).sortedBy { it.id },
        )

        suspend fun execute(sql: String) {
            driver.execute(null, sql, 0).await()
        }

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
                            Chapters.Adapter(MemoColumnAdapter, ChapterThumbnailColumnAdapter),
                            History.Adapter(DateColumnAdapter),
                            Mangas.Adapter(
                                genreAdapter = StringListColumnAdapter,
                                update_strategyAdapter = UpdateStrategyColumnAdapter,
                                alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                                memoAdapter = MemoColumnAdapter,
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
