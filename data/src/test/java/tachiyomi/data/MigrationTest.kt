package tachiyomi.data

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/** Upgrades a Nekori v37 database through the current migrations and compares with a fresh install. */
class MigrationTest {

    private lateinit var db: Connection

    @BeforeEach
    fun setUp() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        resource("v37-schema.sql").split("\n--;;\n").forEach { db.exec(it) }
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `an upgraded database has the same schema as a fresh install`() {
        migrate()

        DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
            runBlocking { Database.Schema.create(ExecuteOnlyDriver(fresh)).await() }
            db.objects() shouldContainExactly fresh.objects()
            fresh.tables().forEach { table ->
                db.columns(table) shouldContainExactly fresh.columns(table)
                db.rows("PRAGMA foreign_key_list($table)") shouldContainExactly
                    fresh.rows("PRAGMA foreign_key_list($table)")
            }
        }
    }

    @Test
    fun `library state, kitsu rescale, banners, thumbnails, and sources survive the upgrade`() {
        seed()
        migrate()

        db.rows("PRAGMA foreign_key_check").shouldBeEmpty()
        db.rows("PRAGMA integrity_check") shouldContainExactly listOf("ok")
        db.rows("SELECT id, user_favorite_at FROM manga ORDER BY id") shouldContainExactly
            listOf("1|1111", "2|0", "3|null", "4|4444", "5|5555")
        db.rows(
            "SELECT remote_alternative_titles, state_is_novel, user_chapter_flags, remote_banner FROM manga WHERE id = 1",
        ) shouldContainExactly
            listOf("First\u001fSecond, with comma|1|${0x00200000}|https://example.org/banner.jpg")
        db.rows("SELECT remote_thumbnail FROM chapter WHERE id = 1") shouldContainExactly
            listOf("""{"url":"https://example.org/thumb.webp","aspectRatio":1.5}""")
        db.rows("SELECT remote_url FROM manga WHERE id IN (4, 5) ORDER BY id") shouldContainExactly
            listOf("/d", "/d/")
        db.rows("SELECT name, `order`, content_type FROM category ORDER BY id") shouldContainExactly
            listOf("|-1|0", "Reading|0|1", "Reading|1|2")
        // 37.sqm doubles Kitsu (sync_id = 3) score 7.5 -> 15.0, then 40.sqm moves it to manga_track
        db.rows("SELECT tracker_id, score FROM manga_track ORDER BY tracker_id") shouldContainExactly
            listOf("3|15.0", "100|7.5")
        db.rows("SELECT is_novel, is_js FROM source ORDER BY id") shouldContainExactly listOf("0|0", "1|1", "1|0")
    }

    @Test
    fun `unknown times become null but a favorite added at 0 stays in the library`() {
        seed()
        migrate()

        db.rows(
            "SELECT id, state_chapter_last_update, state_cover_last_modified FROM manga WHERE id IN (1, 2) ORDER BY id",
        ) shouldContainExactly listOf("1|null|null", "2|null|null")
        db.rows("SELECT id, remote_date_upload FROM chapter WHERE id IN (1, 3) ORDER BY id") shouldContainExactly
            listOf("1|3000", "3|null")
        db.rows("SELECT DISTINCT start_date, finish_date FROM manga_track") shouldContainExactly listOf("null|null")
        db.rows("SELECT chapter_id, read_at FROM history ORDER BY chapter_id") shouldContainExactly
            listOf("1|7777", "2|null", "5|null")
        db.rows("SELECT id, lastRead FROM libraryView ORDER BY id") shouldContainExactly
            listOf("1|7777", "2|null", "4|null", "5|null")
    }

    @Test
    fun `cloud sync columns and all 6 sync triggers survive and fire on updates`() {
        seed()
        migrate()

        db.rows("SELECT name FROM sqlite_master WHERE type = 'trigger' ORDER BY name") shouldContainAll listOf(
            "update_manga_version",
            "update_last_modified_at_mangas",
            "update_last_favorited_at_mangas",
            "update_chapter_and_manga_version",
            "update_last_modified_at_chapters",
            "insert_manga_category_update_version",
        )
        // Note: seed() inserts manga_category for manga 1, which bumps version 5 -> 6 and stamps last_modified_at.
        val initialMangaSync = db.rows(
            "SELECT version, is_syncing, last_modified_at, favorite_modified_at FROM manga WHERE id = 1",
        )
            .single().split("|")
        initialMangaSync[0].toLong() shouldBe 6L
        initialMangaSync[1].toLong() shouldBe 0L
        initialMangaSync[2].toLong() shouldBeGreaterThan 1_000_000_000L
        initialMangaSync[3].toLong() shouldBe 999L
        db.rows("SELECT version, is_syncing, last_modified_at FROM chapter WHERE id = 1") shouldContainExactly
            listOf("3|0|6789")

        // Unfavorite (non-null -> NULL) bumps manga version, updates last_modified_at & favorite_modified_at in epoch seconds
        db.exec("UPDATE manga SET user_favorite_at = NULL WHERE id = 1")
        val afterUnfavorite = db.rows(
            "SELECT version, last_modified_at, favorite_modified_at FROM manga WHERE id = 1",
        ).single().split("|")
        afterUnfavorite[0].toLong() shouldBe 7L
        val favMod1 = afterUnfavorite[2].toLong()
        val lastMod1 = afterUnfavorite[1].toLong()
        lastMod1 shouldBeGreaterThan 1_000_000_000L
        lastMod1 shouldBeLessThan 10_000_000_000L
        favMod1 shouldBeGreaterThan 1_000_000_000L
        favMod1 shouldBeLessThan 10_000_000_000L

        // Re-favorite (NULL -> non-null) bumps manga version again
        db.exec("UPDATE manga SET user_favorite_at = 2000 WHERE id = 1")
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("8")

        // Changing user_favorite_at between two non-null values does NOT bump version
        db.exec("UPDATE manga SET user_favorite_at = 3000 WHERE id = 1")
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("8")

        // Chapter read/bookmark/last_page_read updates bump both chapter.version and manga.version + chapter.last_modified_at
        db.exec("UPDATE chapter SET user_last_page_read = 42 WHERE id = 1")
        val chAfterPage = db.rows("SELECT version, last_modified_at FROM chapter WHERE id = 1").single().split("|")
        chAfterPage[0].toLong() shouldBe 4L
        chAfterPage[1].toLong() shouldBeGreaterThan 1_000_000_000L
        chAfterPage[1].toLong() shouldBeLessThan 10_000_000_000L
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("9")

        db.exec("UPDATE chapter SET user_bookmark = 0 WHERE id = 1")
        db.rows("SELECT version FROM chapter WHERE id = 1") shouldContainExactly listOf("5")
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("10")

        db.exec("UPDATE chapter SET user_read = 0 WHERE id = 1")
        db.rows("SELECT version FROM chapter WHERE id = 1") shouldContainExactly listOf("6")
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("11")

        // Inserting into manga_category bumps manga.version
        db.exec("INSERT INTO manga_category(manga_id, category_id) VALUES (1, 1)")
        db.rows("SELECT version FROM manga WHERE id = 1") shouldContainExactly listOf("12")

        // is_syncing = 1 suppresses version bumps (entry 2 has is_syncing = 1)
        val ch2VersionBefore = db.rows("SELECT version FROM chapter WHERE id = 5").single().toLong()
        val m2VersionBefore = db.rows("SELECT version FROM manga WHERE id = 2").single().toLong()
        db.exec("UPDATE chapter SET user_read = 1 WHERE id = 5")
        db.rows("SELECT version FROM manga WHERE id = 2") shouldContainExactly listOf(m2VersionBefore.toString())
        db.rows("SELECT version FROM chapter WHERE id = 5") shouldContainExactly
            listOf((ch2VersionBefore + 1).toString())
    }

    @Test
    fun `duplicate entries and chapters merge into the library copy including novel tables`() {
        seed()
        manga(id = 20, url = "/dup", favorite = 0, added = 0, novel = 1, alt = "Other")
        manga(id = 21, url = "/dup", favorite = 1, added = 0)
        manga(id = 22, url = "/dup", favorite = 1, added = 2222)
        chapter(id = 30, manga = 20, url = "/same", read = 1, fetched = 0)
        chapter(id = 31, manga = 21, url = "/same", bookmark = 1, fetched = 500)
        chapter(id = 32, manga = 22, url = "/same")
        chapter(id = 33, manga = 22, url = "/own")
        db.exec("INSERT INTO history(chapter_id, last_read, time_read) VALUES (31, 100, 5), (32, 300, 7)")
        db.exec("INSERT INTO mangas_categories(manga_id, category_id) VALUES (20, 1), (21, 2), (22, 2)")
        track(manga = 20, tracker = 101, lastRead = 9)
        track(manga = 21, tracker = 101, lastRead = 2)
        track(manga = 22, tracker = 101, lastRead = 4)
        track(manga = 20, tracker = 102, lastRead = 1)

        // Seed all 4 novel tables across duplicate mangas (20, 21, 22) and chapters (30, 31, 32, 33)
        db.exec("INSERT INTO novel_layouts(manga_id, layout, total_pages) VALUES (20, 1, 0), (21, 2, 3)")
        db.exec(
            "INSERT INTO novel_sections(_id, manga_id, kind, name, page_number, sort_order) VALUES " +
                "(100, 21, 2, '1', 1, 0), (101, 22, 2, '1', 1, 1), (102, 22, 2, '2', 2, 2)",
        )
        db.exec(
            "INSERT INTO novel_chapter_sections(chapter_id, section_id, position) VALUES " +
                "(31, 100, 0), (32, 101, 1), (33, 102, 0)",
        )
        db.exec(
            "INSERT INTO reading_sessions(_id, chapter_id, started_at, ended_at, read_duration) VALUES " +
                "(200, 30, 1000, 2000, 1000), (201, 32, 3000, 4500, 1500), (202, 33, 5000, 5500, 500)",
        )
        db.exec("UPDATE mangas SET total_count = 99, read_count = 99, last_read = 99 WHERE _id = 21")
        migrate()

        db.rows("PRAGMA foreign_key_check").shouldBeEmpty()
        db.rows(
            "SELECT id, user_favorite_at, remote_alternative_titles, state_is_novel FROM manga " +
                "WHERE remote_url = '/dup'",
        ) shouldContainExactly listOf("21|2222|Other|1")
        db.rows(
            "SELECT id, remote_url, user_read, user_bookmark, state_date_fetch FROM chapter " +
                "WHERE manga_id = 21 ORDER BY id",
        ) shouldContainExactly listOf("31|/same|1|1|500", "33|/own|0|0|2000")
        db.rows("SELECT chapter_id, read_at, read_duration FROM history WHERE manga_id = 21") shouldContainExactly
            listOf("31|300|12")
        db.rows("SELECT category_id FROM manga_category WHERE manga_id = 21") shouldContainExactly listOf("2")
        db.rows(
            "SELECT tracker_id, last_chapter_read FROM manga_track WHERE manga_id = 21 ORDER BY tracker_id",
        ) shouldContainExactly listOf("101|4.0", "102|1.0")

        // Verify all 4 novel tables repointed cleanly to manga 21 and surviving chapters 31 & 33
        db.rows("SELECT manga_id, layout, total_pages FROM novel_layouts WHERE manga_id = 21") shouldContainExactly
            listOf("21|2|3")
        db.rows(
            "SELECT _id, manga_id, kind, name FROM novel_sections WHERE manga_id = 21 ORDER BY _id",
        ) shouldContainExactly listOf("100|21|2|1", "102|21|2|2")
        db.rows(
            "SELECT chapter_id, section_id, position FROM novel_chapter_sections ORDER BY chapter_id",
        ) shouldContainExactly listOf("31|100|0", "33|102|0")
        db.rows(
            "SELECT _id, chapter_id, read_duration FROM reading_sessions ORDER BY _id",
        ) shouldContainExactly listOf("200|31|1000", "201|31|1500", "202|33|500")

        // Verify novel_chapter_sections_same_manga trigger rejects cross-manga assignment after upgrade
        assertThrows<SQLException> {
            db.exec("INSERT INTO novel_chapter_sections(chapter_id, section_id, position) VALUES (1, 100, 0)")
        }

        // Verify CASCADE delete from manga(id) removes all novel child rows cleanly
        db.exec("DELETE FROM manga WHERE id = 21")
        db.rows("PRAGMA foreign_key_check").shouldBeEmpty()
        db.rows("SELECT manga_id FROM novel_layouts WHERE manga_id = 21").shouldBeEmpty()
        db.rows("SELECT _id FROM novel_sections WHERE manga_id = 21").shouldBeEmpty()
        db.rows("SELECT chapter_id FROM novel_chapter_sections").shouldBeEmpty()
        db.rows("SELECT _id FROM reading_sessions").shouldBeEmpty()

        aggregates() shouldBe viewAggregates()
    }

    @Test
    fun `rows left behind by deleted entries are dropped`() {
        seed()
        db.exec("PRAGMA foreign_keys = OFF")
        chapter(id = 40, manga = 404)
        db.exec("INSERT INTO history(chapter_id, last_read, time_read) VALUES (40, 1, 1), (405, 1, 1)")
        db.exec("INSERT INTO mangas_categories(manga_id, category_id) VALUES (404, 1), (1, 404)")
        db.exec("INSERT INTO excluded_scanlators(manga_id, scanlator) VALUES (404, 'x')")
        db.exec("INSERT INTO novel_layouts(manga_id, layout, total_pages) VALUES (404, 1, 0)")
        db.exec("INSERT INTO novel_sections(_id, manga_id, kind, name) VALUES (404, 404, 0, 'Orphan')")
        db.exec("INSERT INTO novel_chapter_sections(chapter_id, section_id) VALUES (40, 404)")
        db.exec(
            "INSERT INTO reading_sessions(_id, chapter_id, started_at, ended_at, read_duration) VALUES (404, 40, 10, 20, 10)",
        )
        track(manga = 404, tracker = 101, lastRead = 1)
        migrate()

        db.rows("PRAGMA foreign_key_check").shouldBeEmpty()
        db.rows("SELECT id FROM chapter WHERE manga_id = 404").shouldBeEmpty()
        db.rows("SELECT manga_id FROM novel_layouts WHERE manga_id = 404").shouldBeEmpty()
        db.rows("SELECT _id FROM novel_sections WHERE manga_id = 404").shouldBeEmpty()
        db.rows("SELECT chapter_id FROM novel_chapter_sections WHERE chapter_id = 40").shouldBeEmpty()
        db.rows("SELECT _id FROM reading_sessions WHERE _id = 404").shouldBeEmpty()
        db.rows("SELECT manga_id, category_id FROM manga_category ORDER BY manga_id") shouldContainExactly
            listOf("1|2", "2|1")
    }

    @Test
    fun `aggregates match the library view after the upgrade and after each write`() {
        seed()
        migrate()
        aggregates() shouldBe viewAggregates()

        db.exec(
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_date_upload, " +
                "remote_order, remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                "VALUES (10, 1, '/10', '10', 1, 5000, 0, x'7b7d', 1, 0, 0, 4000)",
        )
        aggregates() shouldBe viewAggregates()

        db.exec("UPDATE chapter SET user_read = 1, user_bookmark = 1 WHERE id = 2")
        aggregates() shouldBe viewAggregates()

        db.exec("UPDATE history SET read_at = 8888 WHERE chapter_id = 1")
        aggregates() shouldBe viewAggregates()

        db.exec("DELETE FROM chapter WHERE id = 10")
        aggregates() shouldBe viewAggregates()
    }

    @Test
    fun `deletes skip the recompute only while aggregates are suspended`() {
        seed()
        migrate()
        val before = aggregates()

        db.exec("INSERT INTO tsundoku_aggregate_suspension(manga_id) VALUES (1)")
        db.exec("DELETE FROM chapter WHERE id = 2")
        aggregates() shouldBe before

        db.exec("DELETE FROM tsundoku_aggregate_suspension")
        db.exec("DELETE FROM chapter WHERE id = 3")
        aggregates() shouldBe viewAggregates()
    }

    @Test
    fun `decreasing or removing the last eligible history uses the remaining max`() {
        seed()
        migrate()
        db.exec("UPDATE history SET read_at = 100 WHERE chapter_id = 1")
        db.exec("UPDATE history SET read_at = 200 WHERE chapter_id = 2")
        db.exec("UPDATE history SET read_at = 150 WHERE chapter_id = 5")
        db.exec("INSERT INTO history(manga_id,chapter_id,read_at,read_duration) VALUES (1,4,300,2)")
        aggregates() shouldBe viewAggregates() // Chapter 4's scanlator is excluded.
        db.exec("UPDATE history SET read_at = 400 WHERE chapter_id = 4")
        aggregates() shouldBe viewAggregates()
        db.exec("INSERT INTO history(manga_id,chapter_id,read_at,read_duration) VALUES (1,3,200,3)")
        db.exec("UPDATE history SET read_at = NULL WHERE chapter_id = 2")
        aggregates() shouldBe viewAggregates() // Chapter 3 still ties the previous maximum.
        db.exec("DELETE FROM chapter WHERE id = 3")
        aggregates() shouldBe viewAggregates() // FK cascade, not the manual reset query.
        db.rows("SELECT id FROM manga WHERE id IN (1,2) ORDER BY state_last_read DESC") shouldBe listOf("2", "1")
        db.exec("UPDATE history SET read_at = 75 WHERE chapter_id = 1")
        aggregates() shouldBe viewAggregates()
        db.exec("DELETE FROM history WHERE chapter_id = 1")
        aggregates() shouldBe viewAggregates()
        db.rows("SELECT state_last_read FROM manga WHERE id = 1") shouldBe listOf("0")
    }

    @Test
    fun `migration repairs stale last read without changing version or edit timestamps`() {
        seed()
        migrate(to = 43)
        db.exec("UPDATE history SET read_at = 100 WHERE chapter_id = 1")
        db.exec("INSERT INTO history(manga_id,chapter_id,read_at,read_duration) VALUES (1,4,300,2)")
        db.exec("UPDATE manga SET state_last_read = 9999 WHERE id IN (1,2)")
        val syncState = db.rows("SELECT id, version, last_modified_at, favorite_modified_at FROM manga ORDER BY id")

        migrate(from = 43)

        db.rows("SELECT state_last_read FROM manga WHERE id IN (1,2) ORDER BY id") shouldBe listOf("100", "0")
        aggregates() shouldBe viewAggregates()
        db.rows("SELECT id, version, last_modified_at, favorite_modified_at FROM manga ORDER BY id") shouldBe syncState
        db.rows("PRAGMA foreign_key_check").shouldBeEmpty()
    }

    private fun migrate(from: Long = 37, to: Long = Database.Schema.version) {
        db.exec("PRAGMA foreign_keys = OFF")
        db.autoCommit = false
        runBlocking { Database.Schema.migrate(ExecuteOnlyDriver(db), from, to).await() }
        db.commit()
        db.autoCommit = true
        db.exec("PRAGMA foreign_keys = ON")
    }

    private fun seed() {
        db.exec(
            "INSERT INTO sources(_id, lang, name, is_novel, is_js) " +
                "VALUES (10, 'en', 'Manga', 0, 0), (11, 'en', 'JS novel', 1, 1), (12, 'en', 'Kotlin novel', 1, 0)",
        )
        manga(
            id = 1,
            url = "/a",
            favorite = 1,
            added = 1111,
            novel = 1,
            flags = 0x00200000,
            alt = "First\u001fSecond, with comma",
            version = 5,
            lastModifiedAt = 12345,
            banner = "https://example.org/banner.jpg",
        )
        manga(id = 2, url = "/b", favorite = 1, added = 0)
        manga(id = 3, url = "/c", favorite = 0, added = 3333)
        manga(id = 4, url = "/d", favorite = 1, added = 4444)
        manga(id = 5, url = "/d/", favorite = 1, added = 5555)
        db.exec("INSERT INTO excluded_scanlators(manga_id, scanlator) VALUES (1, 'excluded')")
        chapter(
            id = 1,
            manga = 1,
            read = 1,
            bookmark = 1,
            version = 3,
            lastModifiedAt = 6789,
            thumbnail = """{"url":"https://example.org/thumb.webp","aspectRatio":1.5}""",
        )
        chapter(id = 2, manga = 1)
        chapter(id = 3, manga = 1, uploaded = 0)
        chapter(id = 4, manga = 1, scanlator = "excluded", fetched = 9000, uploaded = 9000)
        chapter(id = 5, manga = 2)
        chapter(id = 6, manga = 3)
        db.exec("INSERT INTO history(chapter_id, last_read, time_read) VALUES (1, 7777, 5), (2, 0, 0), (5, NULL, 0)")
        db.exec("UPDATE mangas SET is_syncing = 1 WHERE _id = 2")
        db.exec(
            "INSERT INTO categories(_id, name, sort, flags, content_type) " +
                "VALUES (1, 'Reading', 1, 0, 1), (2, 'Reading', 1, 0, 2)",
        )
        db.exec("INSERT INTO mangas_categories(manga_id, category_id) VALUES (1, 2), (2, 1)")
        track(manga = 1, tracker = 3, lastRead = 1)
        track(manga = 1, tracker = 100, lastRead = 1)
    }

    private fun track(manga: Int, tracker: Int, lastRead: Int) {
        db.exec(
            "INSERT INTO manga_sync(manga_id, sync_id, remote_id, title, last_chapter_read, total_chapters, " +
                "status, score, remote_url, start_date, finish_date) " +
                "VALUES ($manga, $tracker, 1, 'A', $lastRead, 2, 1, 7.5, '', 0, 0)",
        )
    }

    private fun manga(
        id: Int,
        url: String,
        favorite: Int,
        added: Long,
        novel: Int = 0,
        flags: Int = 0,
        alt: String? = null,
        version: Long = 0,
        lastModifiedAt: Long = 0,
        banner: String? = null,
    ) {
        db.prepareStatement(
            "INSERT INTO mangas(_id, source, url, title, alternative_titles, status, favorite, initialized, viewer, " +
                "chapter_flags, cover_last_modified, date_added, is_novel, favorite_modified_at, version, " +
                "last_modified_at, banner) " +
                "VALUES (?, 10, ?, ?, ?, 0, ?, 1, 0, ?, 0, ?, ?, 999, ?, ?, ?)",
        ).use {
            listOf(id, url, "Title $id", alt, favorite, flags, added, novel, version, lastModifiedAt, banner)
                .forEachIndexed { index, value -> it.setObject(index + 1, value) }
            it.executeUpdate()
        }
    }

    private fun chapter(
        id: Int,
        manga: Int,
        read: Int = 0,
        bookmark: Int = 0,
        scanlator: String? = null,
        fetched: Long = 2000,
        uploaded: Long = 3000,
        url: String = "/$id",
        version: Long = 0,
        lastModifiedAt: Long = 0,
        thumbnail: String? = null,
    ) {
        val quoted = scanlator?.let { "'$it'" } ?: "NULL"
        val quotedThumb = thumbnail?.let { "'$it'" } ?: "NULL"
        db.exec(
            "INSERT INTO chapters(_id, manga_id, url, name, scanlator, read, bookmark, last_page_read, " +
                "chapter_number, source_order, date_fetch, date_upload, version, last_modified_at, thumbnail) " +
                "VALUES ($id, $manga, '$url', '$id', $quoted, $read, $bookmark, 0, 1, 0, $fetched, $uploaded, " +
                "$version, $lastModifiedAt, $quotedThumb)",
        )
    }

    private fun aggregates() = db.rows(
        "SELECT id, state_total_count, state_read_count, state_latest_upload, state_chapter_fetched_at, " +
            "state_last_read, state_bookmark_count FROM manga WHERE user_favorite_at IS NOT NULL ORDER BY id",
    )

    private fun viewAggregates() = db.rows(
        "SELECT id, totalCount, readCount, ifnull(latestUpload, 0), ifnull(chapterFetchedAt, 0), " +
            "ifnull(lastRead, 0), bookmarkCount FROM libraryView ORDER BY id",
    )

    private fun resource(name: String) =
        checkNotNull(javaClass.getResource("/migrations/$name")).readText().replace("\r\n", "\n")

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.rows(sql: String): List<String> = createStatement().use { statement ->
        statement.executeQuery(sql).use { result ->
            buildList {
                while (result.next()) {
                    add((1..result.metaData.columnCount).joinToString("|") { result.getString(it) ?: "null" })
                }
            }
        }
    }

    // DROP COLUMN makes SQLite rewrite double-quoted strings in stored triggers, so quoting is normalised
    private fun Connection.objects() = rows(
        "SELECT type, name, tbl_name, CASE WHEN type = 'table' THEN '' ELSE sql END FROM sqlite_master " +
            "WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name",
    ).map {
        it.replace("IF NOT EXISTS ", "")
            .replace("''", "'")
            .replace('"', '\'')
            .replace(Regex("\\s+"), " ")
    }

    private fun Connection.tables() =
        rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")

    private fun Connection.columns(table: String) = rows("PRAGMA table_info($table)")

    /** The generated schema only runs statements without arguments or results. */
    private class ExecuteOnlyDriver(private val connection: Connection) : SqlDriver {
        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            connection.createStatement().use { it.execute(sql) }
            return QueryResult.Value(0L)
        }

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> = throw UnsupportedOperationException()

        override fun newTransaction(): QueryResult<Transacter.Transaction> = throw UnsupportedOperationException()
        override fun currentTransaction(): Transacter.Transaction? = null
        override fun addListener(vararg queryKeys: String, listener: Query.Listener) = Unit
        override fun removeListener(vararg queryKeys: String, listener: Query.Listener) = Unit
        override fun notifyListeners(vararg queryKeys: String) = Unit
        override fun close() = Unit
    }
}
