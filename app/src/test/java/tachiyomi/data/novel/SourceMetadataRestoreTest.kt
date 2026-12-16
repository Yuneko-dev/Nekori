package tachiyomi.data.novel

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.backupChapterRawMemoMapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Instant

class SourceMetadataRestoreTest {
    private val empty = JsonObject(emptyMap())

    @Test
    fun `backup memo bytes round trip through new work and chapter inserts without changing paths`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val workMemo = SourceMetadata.mergeWork(
                buildJsonObject { put("user", "keep") },
                SourceMetadata.Work(authors = listOf(" A,B ", " A,B "), ratingOutOfFive = 0.0, contentType = "mixed"),
            )
            val chapterMemo = SourceMetadata.mergeChapter(
                empty,
                SourceMetadata.Chapter(cover = "//cover//x/", contentType = "image", scanlators = listOf("A,B", "A,B")),
            )
            val incoming = BackupManga(
                source = 991L,
                url = " //new//work/#tail/ ",
                title = "Novel",
                isNovel = true,
                memo = MemoColumnAdapter.encode(workMemo),
                chapters = listOf(
                    BackupChapter(
                        url = " //new//chapter/#tail/ ",
                        name = "Chapter",
                        read = true,
                        bookmark = true,
                        lastPageRead = 37L,
                        memo = MemoColumnAdapter.encode(chapterMemo),
                    ),
                ),
            )
            val id = fixture.restorer().restore(incoming, emptyList())
            val work = fixture.works.getMangaById(id)
            val chapter = fixture.chapters.getChapterByMangaId(id, false).single()
            assertEquals(incoming.url, work.url)
            assertEquals(incoming.chapters.single().url, chapter.url)
            assertEquals(workMemo, work.memo)
            assertEquals(chapterMemo, chapter.memo)
            assertEquals(
                SourceMetadata.ContentHints("mixed", "image"),
                SourceMetadata.contentHints(work.memo, chapter.memo),
            )
            assertEquals(id, fixture.restorer().restore(incoming, emptyList()))
            assertEquals(chapter.id, fixture.chapters.getChapterByMangaId(id, false).single().id)
        }
    }

    @Test
    fun `restore uses newer source snapshot keeps local ties and preserves local custom keys`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            for (backupVersion in listOf(4L, 5L, 6L)) {
                val localRoot = Json.parseToJsonElement(
                    """{"customInfo":{"author":"user"},"sourceInfo":{"author":"local source"},""" +
                        """"unrelated":{"keep":true},"nekori.source.work.v1":{"future":"local",""" +
                        """"authors":["local"],"genres":["keep"],"ratingOutOfFive":4},""" +
                        """"nekori.source.chapter.v1":{"future":"local","scanlators":["local"],""" +
                        """"cover":"keep","contentType":"mixed"}}""",
                ).jsonObject
                val work = fixture.work("//version/$backupVersion/", memo = localRoot, favorite = true)
                fixture.works.update(MangaUpdate(work.id) { version = 5L })
                val chapter = fixture.chapter(work, "//chapter//#same/", localRoot)
                fixture.chapters.update(ChapterUpdate(chapter.id) { version = 5L })
                val backupRoot = Json.parseToJsonElement(
                    """{"customInfo":{"author":"backup must not win"},"unrelated":"backup",""" +
                        """"added":"fill","nekori.source.work.v1":{"future":"backup","extraUnknown":[1,""" +
                        """2],"authors":[],"ratingOutOfFive":0},""" +
                        """"nekori.source.chapter.v1":{"future":"backup","scanlators":[],""" +
                        """"contentType":"image"}}""",
                ).jsonObject
                val backup = backup(work, backupRoot, chapter, backupRoot, backupVersion)
                fixture.restorer().restore(backup, emptyList())
                val savedWork = fixture.works.getMangaById(work.id)
                val savedChapter = fixture.chapters.getChapterById(chapter.id)!!
                for (memo in listOf(savedWork.memo, savedChapter.memo)) {
                    assertEquals(localRoot["customInfo"], memo["customInfo"])
                    assertEquals(localRoot["sourceInfo"], memo["sourceInfo"])
                    assertEquals(localRoot["unrelated"], memo["unrelated"])
                    assertEquals(backupRoot["added"], memo["added"])
                    assertEquals("local", memo[SourceMetadata.WORK_KEY]!!.jsonObject["future"]!!.toString().trim('"'))
                }
                assertEquals(
                    backupRoot[SourceMetadata.WORK_KEY]!!.jsonObject["extraUnknown"],
                    savedWork.memo[SourceMetadata.WORK_KEY]!!.jsonObject["extraUnknown"],
                )
                assertEquals(localRoot[SourceMetadata.WORK_KEY], savedChapter.memo[SourceMetadata.WORK_KEY])
                assertEquals(localRoot[SourceMetadata.CHAPTER_KEY], savedWork.memo[SourceMetadata.CHAPTER_KEY])
                val backupWins = backupVersion > 5L
                assertEquals(
                    if (backupWins) emptyList<String>() else listOf("local"),
                    SourceMetadata.work(savedWork.memo)?.authors,
                )
                assertEquals(if (backupWins) 0.0 else 4.0, SourceMetadata.work(savedWork.memo)?.ratingOutOfFive)
                assertEquals(listOf("keep"), SourceMetadata.work(savedWork.memo)?.genres)
                assertEquals(
                    if (backupWins) emptyList<String>() else listOf("local"),
                    SourceMetadata.chapter(savedChapter.memo)?.scanlators,
                )
                assertEquals(
                    if (backupWins) "image" else "mixed",
                    SourceMetadata.chapter(savedChapter.memo)?.contentType,
                )
                assertEquals("keep", SourceMetadata.chapter(savedChapter.memo)?.cover)
                assertEquals(chapter.id, savedChapter.id)
                assertEquals(maxOf(5L, backupVersion), savedChapter.version)
                assertEquals(chapter.read, savedChapter.read)
                assertEquals(chapter.bookmark, savedChapter.bookmark)
                assertEquals(chapter.lastPageRead, savedChapter.lastPageRead)
                fixture.restorer().restore(backup, emptyList())
                assertEquals(savedWork.memo, fixture.works.getMemo(work.id))
                assertEquals(savedChapter.memo, fixture.chapters.getChapterById(chapter.id)!!.memo)
            }
        }
    }

    @Test
    fun `old backup keeps local metadata and treats raw slash variant as another work`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val memo = SourceMetadata.mergeWork(
                empty,
                SourceMetadata.Work(ratingOutOfFive = 0.0, contentType = "video"),
            )
            val work = fixture.work("/work/", memo = memo)
            val chapterMemo = SourceMetadata.mergeChapter(empty, SourceMetadata.Chapter(scanlators = listOf("keep")))
            val chapter = fixture.chapter(work, "/chapter/", chapterMemo)
            fixture.restorer().restore(backup(work, empty, chapter, empty, 999L), emptyList())
            assertEquals(memo, fixture.works.getMemo(work.id))
            assertEquals(chapterMemo, fixture.chapters.getChapterById(chapter.id)!!.memo)
            val other = fixture.restorer().restore(
                BackupManga(source = work.source, url = "/work", title = "Other", isNovel = true),
                emptyList(),
            )
            assertNotEquals(work.id, other)
        }
    }

    @Test
    fun `metadata-only chapter restore runs and raw backup mapper retains large bytes verbatim`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work()
            val chapter = fixture.chapter(work, "//raw//#chapter/")
            val memo = SourceMetadata.mergeChapter(
                empty,
                SourceMetadata.Chapter(contentType = "image", scanlators = emptyList()),
            )
            fixture.restorer().restore(backup(work, empty, chapter, memo, chapter.version + 1L), emptyList())
            assertEquals(memo, fixture.chapters.getChapterById(chapter.id)!!.memo)
            val title = "x".repeat(65_536)
            val bytes = """{ "nekori.source.chapter.v1" : { "title" : "$title", "contentType" : "image" } }"""
                .encodeToByteArray()
            val raw = backupChapterRawMemoMapper(
                chapter.url, chapter.name, null, true, true, 37, 1.0, 0L,
                Instant.fromEpochMilliseconds(0L), Instant.fromEpochMilliseconds(100L), 0L, 0L, bytes, null,
            )
            assertArrayEquals(bytes, raw.memo)
            assertEquals("image", SourceMetadata.chapter(raw.toChapterImpl().memo)?.contentType)
        }
    }

    private fun backup(
        work: Manga,
        workMemo: JsonObject,
        chapter: Chapter,
        chapterMemo: JsonObject,
        version: Long,
    ) = BackupManga(
        source = work.source,
        url = work.url,
        title = work.title,
        isNovel = true,
        version = version,
        memo = MemoColumnAdapter.encode(workMemo),
        chapters = listOf(
            BackupChapter(
                url = chapter.url, name = chapter.name, scanlator = chapter.scanlator,
                read = chapter.read, bookmark = chapter.bookmark, lastPageRead = chapter.lastPageRead.toLong(),
                chapterNumber = chapter.chapterNumber.toFloat(), sourceOrder = chapter.sourceOrder,
                dateUpload = chapter.dateUpload?.toEpochMilliseconds() ?: 0L,
                version = version,
                memo = MemoColumnAdapter.encode(chapterMemo),
            ),
        ),
    )
}
