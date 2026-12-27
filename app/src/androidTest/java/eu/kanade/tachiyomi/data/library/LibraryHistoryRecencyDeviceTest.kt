package eu.kanade.tachiyomi.data.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConcurrencyModel.SingleReaderWriter
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import eu.kanade.domain.manga.interactor.SetExcludedScanlators
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga

@RunWith(AndroidJUnit4::class)
class LibraryHistoryRecencyDeviceTest {
    @Test
    fun resettingHistoryImmediatelyReordersTheLibraryWithoutDroppingReadDuration() = runBlocking {
        // A private in-memory database and preference store; never open the installed app's library.
        val driver = AndroidxSqliteDriver(
            connectionFactory = object : AndroidxSqliteConnectionFactory {
                override val driver: SQLiteDriver = BundledSQLiteDriver()

                override fun createConnection(name: String): SQLiteConnection = driver.open(name)
            },
            databaseType = AndroidxSqliteDatabaseType.Memory,
            schema = Database.Schema,
            configuration = AndroidxSqliteConfiguration(
                isForeignKeyConstraintsEnabled = true,
                concurrencyModel = SingleReaderWriter(),
            ),
        )
        try {
            suspend fun exec(sql: String) = driver.execute(null, sql, 0).await()
            for (id in 1..2) {
                exec(
                    """
                    INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                        remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                        state_chapter_fetch_interval, state_initialized)
                    VALUES ($id, 1, '/$id', 'Title $id', 0, 0, X'7b7d', 1, '', 0, 0, 0, 1)
                    """.trimIndent(),
                )
            }
            for ((id, manga, time) in listOf(Triple(11, 1, 100), Triple(12, 1, 200), Triple(21, 2, 150))) {
                exec(
                    """
                    INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order,
                        remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch)
                    VALUES ($id, $manga, '/$id', 'Chapter $id', 1, 0, X'7b7d', 0, 0, 0, 0)
                    """.trimIndent(),
                )
                exec(
                    "INSERT INTO history(id, manga_id, chapter_id, read_at, read_duration) " +
                        "VALUES ($id,$manga,$id,$time,10)",
                )
            }
            exec("UPDATE chapter SET remote_scanlator = 'hidden' WHERE id = 12")
            val db = DatabaseBindings.providesDatabase(driver)
            val repo = HistoryRepositoryImpl(db)
            val library = GetLibraryManga(MangaRepositoryImpl(db), LibraryPreferences(InMemoryPreferenceStore()))
            val remove = RemoveHistory(repo, library)
            suspend fun recency() = library.subscribe().first().sortedBy { it.id }.map {
                it.id to (it.lastRead?.toEpochMilliseconds() ?: 0L)
            }
            library.await()
            assertEquals(listOf(1L to 200L, 2L to 150L), recency())
            val exclusions = SetExcludedScanlators(db, library)
            exclusions.await(1L, setOf("hidden"))
            assertEquals(listOf(1L to 100L, 2L to 150L), recency())
            exclusions.await(1L, emptySet())
            assertEquals(listOf(1L to 200L, 2L to 150L), recency())
            remove.await(repo.getHistory("").first().single { it.chapterId == 12L })
            assertEquals(listOf(1L to 100L, 2L to 150L), recency())
            assertEquals(30L, repo.getTotalReadDuration())
            remove.await(1L)
            assertEquals(listOf(1L to 0L, 2L to 150L), recency())
            assertEquals(30L, repo.getTotalReadDuration())
            assertTrue(remove.awaitAll())
            assertEquals(listOf(1L to 0L, 2L to 0L), recency())
            assertEquals(0L, repo.getTotalReadDuration())
        } finally {
            driver.close()
        }
    }
}
