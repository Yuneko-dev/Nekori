package tachiyomi.data.updates

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.Database
import tachiyomi.data.UpdatesQueries

class UpdatesChapterNumberMappingTest {

    @ParameterizedTest
    @ValueSource(strings = ["", " \t\n", "Source title"])
    fun `both update queries and repository mapper preserve raw name number and path`(name: String) = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            Database.Schema.create(driver).await()
            driver.execute(
                null,
                """
                INSERT INTO mangas (
                    _id, source, url, title, status, favorite, initialized,
                    viewer, chapter_flags, cover_last_modified, date_added, is_novel
                ) VALUES (1, 91, 'novel//raw#path', 'Novel', 0, 1, 1, 0, 0, 0, 0, 1)
                """.trimIndent(),
                0,
            ).await()
            val path = "chapter//raw#path/"
            driver.execute(
                null,
                """
                INSERT INTO chapters (
                    _id, manga_id, url, name, read, bookmark, last_page_read,
                    chapter_number, source_order, date_fetch, date_upload
                ) VALUES (7, 1, ?, ?, 0, 0, 13, ?, 0, 100, 50)
                """.trimIndent(),
                3,
            ) {
                bindString(0, path)
                bindString(1, name)
                bindDouble(2, 12.125)
            }.await()
            val queries = UpdatesQueries(driver)
            val repository = UpdatesRepositoryImpl(mockk<Database> { every { updatesQueries } returns queries })
            val results = listOf(
                repository.awaitWithRead(read = false, after = 0, limit = 10, offset = 0).single(),
                repository.subscribeWithRead(read = false, after = 0, limit = 10, offset = 0).first().single(),
                repository.subscribeAll(
                    after = 0,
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
                assertEquals(13L, update.lastPageRead)
                assertEquals(100L, update.dateFetch)
            }
        }
    }
}
