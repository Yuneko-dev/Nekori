package eu.kanade.tachiyomi.data.backup.restore.restorers

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
import tachiyomi.data.manga.MangaMapper
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import kotlin.time.Instant

class MangaRestorerHistoryTrackingTest {

    private class Fixture private constructor(
        private val driver: JdbcSqliteDriver,
        val database: Database,
    ) : AutoCloseable {
        private val chapters = GetChaptersByMangaId(ChapterRepositoryImpl(database))
        val getTracks = GetTracks(TrackRepositoryImpl(database))
        val restorer = MangaRestorer(
            database = database,
            getCategories = GetCategories(CategoryRepositoryImpl(database)),
            getMangaByUrlAndSourceId = GetMangaByUrlAndSourceId(MangaRepositoryImpl(database)),
            getChaptersByMangaId = chapters,
            updateManga = mockk(relaxed = true),
            getTracks = getTracks,
            insertTrack = InsertTrack(TrackRepositoryImpl(database)),
            novelStructureRepository = mockk(relaxed = true),
            fetchInterval = FetchInterval(chapters),
        )

        suspend fun clearFavoriteModifiedAt(mangaId: Long) {
            driver.execute(null, "UPDATE manga SET favorite_modified_at = NULL WHERE id = $mangaId", 0).await()
        }

        override fun close() = driver.close()

        companion object {
            suspend fun create(): Fixture {
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(driver).await()
                    driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                    val database = Database(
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
                    )
                    return Fixture(driver, database)
                } catch (error: Throwable) {
                    driver.close()
                    throw error
                }
            }
        }
    }

    @Test
    fun `restoreHistory stores null last_read instead of epoch zero when lastRead is 0L`() = runBlocking {
        Fixture.create().use { fixture ->
            val chapter = BackupChapter(url = "/ch1", name = "Chapter 1")
            val mangaId = fixture.restorer.restore(
                BackupManga(
                    source = 91L,
                    url = "/zero-history",
                    title = "Zero History",
                    isNovel = true,
                    chapters = listOf(chapter),
                    history = listOf(BackupHistory(url = "/ch1", lastRead = 0L, readDuration = 5_000L)),
                ),
                emptyList(),
            )

            val inserted = fixture.database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList().single()
            assertNull(inserted.read_at)
            assertEquals(5_000L, inserted.read_duration)

            fixture.restorer.restore(
                BackupManga(
                    source = 91L,
                    url = "/zero-history",
                    title = "Zero History",
                    isNovel = true,
                    chapters = listOf(chapter),
                    history = listOf(BackupHistory(url = "/ch1", lastRead = 0L, readDuration = 8_000L)),
                ),
                emptyList(),
            )

            val updated = fixture.database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList().single()
            assertNull(updated.read_at)
            assertEquals(8_000L, updated.read_duration)

            // In DB v17+, NULL read_at is the resetted sentinel cleared by removeResettedHistory().
            fixture.database.historyQueries.removeResettedHistory()
            val afterCleanup = fixture.database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList()
            assertEquals(0, afterCleanup.size)
        }
    }

    @Test
    fun `restoreHistory aggregates duplicate history entries by url using max lastRead and sum readDuration`() =
        runBlocking {
            Fixture.create().use { fixture ->
                val chapter = BackupChapter(url = "/ch1", name = "Chapter 1")
                val mangaId = fixture.restorer.restore(
                    BackupManga(
                        source = 91L,
                        url = "/dup-history",
                        title = "Dup History",
                        isNovel = true,
                        chapters = listOf(chapter),
                        history = listOf(
                            BackupHistory(url = "/ch1", lastRead = 1_000L, readDuration = 2_000L),
                            BackupHistory(url = "/ch1", lastRead = 3_000L, readDuration = 4_500L),
                        ),
                    ),
                    emptyList(),
                )

                val row = fixture.database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList().single()
                assertEquals(Instant.fromEpochMilliseconds(3_000L), row.read_at)
                assertEquals(6_500L, row.read_duration)

                fixture.restorer.restore(
                    BackupManga(
                        source = 91L,
                        url = "/dup-history",
                        title = "Dup History",
                        isNovel = true,
                        chapters = listOf(chapter),
                        history = listOf(BackupHistory(url = "/ch1", lastRead = 0L, readDuration = 7_500L)),
                    ),
                    emptyList(),
                )

                val updated = fixture.database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList().single()
                assertEquals(Instant.fromEpochMilliseconds(3_000L), updated.read_at)
                assertEquals(7_500L, updated.read_duration)
            }
        }

    @Test
    fun `restoreTracking preserves existing remoteId and libraryId when advancing lastChapterRead`() = runBlocking {
        Fixture.create().use { fixture ->
            val mangaId = fixture.restorer.restore(
                BackupManga(
                    source = 91L,
                    url = "/track-novel",
                    title = "Track Novel",
                    isNovel = true,
                    tracking = listOf(
                        BackupTracking(
                            syncId = 1,
                            libraryId = 111L,
                            mediaId = 222L,
                            title = "Track",
                            lastChapterRead = 3F,
                        ),
                    ),
                ),
                emptyList(),
            )

            val initial = fixture.getTracks.await(mangaId).single()
            assertEquals(222L, initial.remoteId)
            assertEquals(111L, initial.libraryId)
            assertEquals(3.0, initial.lastChapterRead)

            fixture.restorer.restore(
                BackupManga(
                    source = 91L,
                    url = "/track-novel",
                    title = "Track Novel",
                    isNovel = true,
                    tracking = listOf(
                        BackupTracking(
                            syncId = 1,
                            libraryId = 999L,
                            mediaId = 888L,
                            title = "Track",
                            lastChapterRead = 8F,
                        ),
                    ),
                ),
                emptyList(),
            )

            val advanced = fixture.getTracks.await(mangaId).single()
            assertEquals(222L, advanced.remoteId)
            assertEquals(111L, advanced.libraryId)
            assertEquals(8.0, advanced.lastChapterRead)

            fixture.restorer.restore(
                BackupManga(
                    source = 91L,
                    url = "/track-novel",
                    title = "Track Novel",
                    isNovel = true,
                    tracking = listOf(
                        BackupTracking(
                            syncId = 1,
                            libraryId = 777L,
                            mediaId = 666L,
                            title = "Track",
                            lastChapterRead = 5F,
                        ),
                    ),
                ),
                emptyList(),
            )

            val unchanged = fixture.getTracks.await(mangaId).single()
            assertEquals(222L, unchanged.remoteId)
            assertEquals(111L, unchanged.libraryId)
            assertEquals(8.0, unchanged.lastChapterRead)
        }
    }

    @Test
    fun `BackupHistory getHistoryImpl maps epoch zero to null and positive millis to Instant`() {
        val zero = BackupHistory(url = "/ch1", lastRead = 0L, readDuration = 5_000L).getHistoryImpl()
        assertNull(zero.readAt)
        assertEquals(5_000L, zero.readDuration)

        val stamped = BackupHistory(
            url = "/ch2",
            lastRead = 1_700_000_000_000L,
            readDuration = 12_000L,
        ).getHistoryImpl()
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_000L), stamped.readAt)
        assertEquals(12_000L, stamped.readDuration)
    }

    @Test
    fun `restore sets non-null favorite_modified_at for new and existing favorites so cloud sync includes them`() =
        runBlocking {
            Fixture.create().use { fixture ->
                val newId = fixture.restorer.restore(
                    BackupManga(
                        source = 91L,
                        url = "/sync-favorite-new",
                        title = "Sync Favorite New",
                        favorite = true,
                        isNovel = true,
                    ),
                    emptyList(),
                )

                val syncedAfterInsert = fixture.database.mangaQueries
                    .getMangasWithFavoriteTimestamp(MangaMapper::mapManga)
                    .awaitAsList()
                val inserted = syncedAfterInsert.single { it.id == newId }
                assertNotNull(inserted.favoriteModifiedAt)
                assertTrue(inserted.favorite)

                // Simulate a pre-fix favorite row whose favorite_modified_at was left NULL
                fixture.clearFavoriteModifiedAt(newId)
                assertTrue(
                    fixture.database.mangaQueries
                        .getMangasWithFavoriteTimestamp(MangaMapper::mapManga)
                        .awaitAsList()
                        .none { it.id == newId },
                )

                fixture.restorer.restore(
                    BackupManga(
                        source = 91L,
                        url = "/sync-favorite-new",
                        title = "Sync Favorite New",
                        favorite = true,
                        isNovel = true,
                    ),
                    emptyList(),
                )

                val syncedAfterRestore = fixture.database.mangaQueries
                    .getMangasWithFavoriteTimestamp(MangaMapper::mapManga)
                    .awaitAsList()
                val restored = syncedAfterRestore.single { it.id == newId }
                assertNotNull(restored.favoriteModifiedAt)
                assertTrue(restored.favorite)
            }
        }
}
