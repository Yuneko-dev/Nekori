@file:Suppress("ktlint:standard:filename")

package tachiyomi.data.novel

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database

class ChapterThumbnailMigrationTest {
    @Test
    fun `schema upgrade adds nullable image columns without changing or backfilling legacy memo`() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            driver.execute(null, "CREATE TABLE mangas (_id INTEGER PRIMARY KEY, title TEXT)", 0).await()
            driver.execute(null, "CREATE TABLE chapters (_id INTEGER PRIMARY KEY, read INTEGER, memo BLOB)", 0).await()
            driver.execute(null, "INSERT INTO mangas VALUES (1, 'Work')", 0).await()
            val legacy = """{"nekori.source.chapter.v1":{"cover":"https://old.example/ignored.webp"}}"""
            driver.execute(null, "INSERT INTO chapters VALUES (1, 1, ?)", 1) {
                bindBytes(0, legacy.encodeToByteArray())
            }.await()

            Database.Schema.migrate(driver, 36, 37).await()

            driver.executeQuery(null, "SELECT read, memo, thumbnail FROM chapters WHERE _id = 1", { cursor ->
                assertTrue(cursor.next().value)
                assertEquals(1L, cursor.getLong(0))
                assertEquals(legacy, cursor.getBytes(1)!!.decodeToString())
                assertNull(cursor.getString(2))
                QueryResult.Value(Unit)
            }, 0).await()
            driver.executeQuery(null, "SELECT title, banner FROM mangas WHERE _id = 1", { cursor ->
                assertTrue(cursor.next().value)
                assertEquals("Work", cursor.getString(0))
                assertNull(cursor.getString(1))
                QueryResult.Value(Unit)
            }, 0).await()
        }
    }
}
