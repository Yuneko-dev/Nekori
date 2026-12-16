package tachiyomi.data.novel

import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelSection
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.source.model.SourceMetadata

class SourceMetadataPersistenceTest {
    private val empty = JsonObject(emptyMap())

    @Test
    fun `browse upserts merge sparse metadata and preserve favorite visible fields and raw keys`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            for (favorite in listOf(false, true)) {
                val memo = SourceMetadata.mergeWork(
                    buildJsonObject { put("user", "keep") },
                    SourceMetadata.Work(authors = listOf("A,B"), ratingOutOfFive = 4.0, contentType = "mixed"),
                )
                val work = fixture.work(path = "//work//$favorite/#x/", memo = memo, favorite = favorite)
                if (favorite) fixture.works.update(MangaUpdate(work.id) { author = "custom visible" })
                val incoming = work.copy(
                    title = "Browse title",
                    author = "not custom",
                    initialized = true,
                    memo = SourceMetadata.mergeWork(
                        empty,
                        SourceMetadata.Work(genres = emptyList(), ratingOutOfFive = 0.0),
                    ),
                )
                val saved = fixture.works.insertNetworkManga(listOf(incoming)).single()
                assertEquals(work.id, saved.id)
                assertEquals(work.url, saved.url)
                assertEquals(memo["user"], saved.memo["user"])
                assertEquals(listOf("A,B"), SourceMetadata.work(saved.memo)?.authors)
                assertEquals(emptyList<String>(), SourceMetadata.work(saved.memo)?.genres)
                assertEquals(0.0, SourceMetadata.work(saved.memo)?.ratingOutOfFive)
                if (favorite) {
                    assertEquals(work.title, saved.title)
                    assertEquals("custom visible", saved.author)
                }
                val missing = fixture.works.insertNetworkManga(listOf(incoming.copy(memo = empty))).single()
                assertEquals(saved.memo, missing.memo)
            }
            val exact = fixture.work("/x")
            val slash = fixture.work("/x/")
            val otherSource = fixture.work("/x", source = exact.source + 1)
            assertNotEquals(exact.id, slash.id)
            assertNotEquals(exact.id, otherSource.id)
        }
    }

    @Test
    fun `memo transaction keeps interleaved source and custom writes and clear keeps metadata`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val original = fixture.work(memo = buildJsonObject { put("unrelated", "keep") }, favorite = true)
            val requestStarted = CompletableDeferred<Unit>()
            val responseReady = CompletableDeferred<Unit>()
            val sourceRefresh = async {
                requestStarted.complete(Unit)
                responseReady.await()
                val source = SManga.create().apply {
                    url = original.url
                    title = original.title
                    author = "source display"
                    memo = SourceMetadata.mergeWork(
                        empty,
                        SourceMetadata.Work(authors = listOf("source,raw", "source,raw"), ratingOutOfFive = 0.0),
                    )
                }
                val updater = UpdateManga(fixture.works, mockk(relaxed = true), mockk<GetLibraryManga>(relaxed = true))
                updater.awaitUpdateFromSource(
                    original.copy(memo = empty),
                    source,
                    manualFetch = false,
                    coverCache = mockk(relaxed = true),
                    libraryPreferences = fixture.preferences,
                    downloadManager = mockk(relaxed = true),
                )
            }
            requestStarted.await()
            val custom = SetCustomMangaInfo(fixture.works)
            assertTrue(
                custom.awaitWithFields(original.id, CustomMangaInfo(author = "old source"), author = "user author"),
            )
            responseReady.complete(Unit)
            assertTrue(sourceRefresh.await())
            val stored = fixture.works.getMangaById(original.id)
            assertEquals("user author", stored.author)
            assertEquals("user author", CustomMangaInfo.from(stored.memo)?.author)
            assertEquals(listOf("source,raw", "source,raw"), SourceMetadata.work(stored.memo)?.authors)
            assertEquals(0.0, SourceMetadata.work(stored.memo)?.ratingOutOfFive)
            assertEquals(original.memo["unrelated"], stored.memo["unrelated"])
            assertTrue(custom.clear(original.id))
            val cleared = fixture.works.getMangaById(original.id)
            assertNull(CustomMangaInfo.from(cleared.memo))
            assertEquals("source display", cleared.author)
            assertEquals(SourceMetadata.work(stored.memo), SourceMetadata.work(cleared.memo))
        }
    }

    @Test
    fun `work memo transaction no-op wrong identity and SQL failure never publish an update`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work(memo = buildJsonObject { put("keep", "original") })
            assertNull(fixture.works.updateWithMemo(work.id) { null })
            assertNull(fixture.works.updateWithMemo(work.id) { MangaUpdate(id = work.id + 99) { memo = empty } })
            fixture.driver.execute(
                null,
                "CREATE TRIGGER metadata_reject BEFORE UPDATE ON manga " +
                    "WHEN NEW.remote_author = 'reject' BEGIN SELECT RAISE(ABORT, 'rejected'); END",
                0,
            ).await()
            val result = fixture.works.updateWithMemo(work.id) {
                MangaUpdate(id = work.id) {
                    author = "reject"
                    memo = SourceMetadata.mergeWork(it, SourceMetadata.Work(contentType = "video"))
                }
            }
            assertNull(result)
            assertEquals(work.memo, fixture.works.getMemo(work.id))
            assertNull(fixture.works.updateWithMemo(Long.MAX_VALUE) { error("missing row callback ran") })
            var cancelled = false
            try {
                fixture.works.updateWithMemo(work.id) { throw CancellationException("caller stopped") }
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(work.memo, fixture.works.getMemo(work.id))
        }
    }

    @Test
    fun `typed chapter patch merges against live memo and rejects ambiguous whole-memo writes`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work()
            val old = SourceMetadata.mergeChapter(
                buildJsonObject { put("user", "keep") },
                SourceMetadata.Chapter(scanlators = listOf("A,B")),
            )
            val chapter = fixture.chapter(work, "//chapter//#raw/", old)
            val pending = ChapterUpdate(chapter.id) { sourceMetadata = SourceMetadata.Chapter(contentType = "image") }
            fixture.chapters.update(
                ChapterUpdate(chapter.id) {
                    memo = buildJsonObject {
                        old.forEach { (key, value) -> put(key, value) }
                        put("lateUser", "preserve")
                    }
                },
            )
            fixture.chapters.update(pending)
            val stored = fixture.chapters.getChapterById(chapter.id)!!
            assertEquals(old["user"], stored.memo["user"])
            assertEquals(listOf("A,B"), SourceMetadata.chapter(stored.memo)?.scanlators)
            assertEquals("image", SourceMetadata.chapter(stored.memo)?.contentType)
            assertEquals("\"preserve\"", stored.memo["lateUser"].toString())
            var rejected = false
            try {
                fixture.chapters.update(
                    ChapterUpdate(chapter.id) {
                        memo = empty
                        sourceMetadata = SourceMetadata.Chapter()
                    },
                )
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
            assertEquals(stored, fixture.chapters.getChapterById(chapter.id))
        }
    }

    @Test
    fun `full flat and volume sync commit metadata-only changes without losing reading state`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            for (layout in listOf(NovelLayout.FLAT, NovelLayout.VOLUME)) {
                val work = fixture.work("/work/$layout/")
                val chapter = fixture.chapter(
                    work,
                    "//chapter//$layout/#tail/",
                    buildJsonObject { put("user", "keep") },
                )
                val sourceChapter = chapter.toSChapter().apply {
                    memo = SourceMetadata.mergeChapter(
                        empty,
                        SourceMetadata.Chapter(cover = "//raw//cover/", scanlators = emptyList()),
                    )
                }
                val source = mockk<Source> { every { id } returns work.source }
                fixture.sync().await(
                    listOf(sourceChapter),
                    work,
                    source,
                    novelStructureOverride = NovelStructure(layout, 0L, mapOf(chapter.url to "Vol 1")),
                )
                val stored = fixture.chapters.getChapterById(chapter.id)!!
                assertEquals(chapter.id, stored.id)
                assertEquals(chapter.url, stored.url)
                assertEquals(chapter.read, stored.read)
                assertEquals(chapter.bookmark, stored.bookmark)
                assertEquals(chapter.lastPageRead, stored.lastPageRead)
                assertEquals(chapter.memo["user"], stored.memo["user"])
                assertEquals("//raw//cover/", SourceMetadata.chapter(stored.memo)?.cover)
                assertEquals(emptyList<String>(), SourceMetadata.chapter(stored.memo)?.scanlators)
                fixture.sync().await(
                    listOf(sourceChapter.apply { memo = empty }),
                    work,
                    source,
                    novelStructureOverride = NovelStructure(layout, 0L, mapOf(chapter.url to "Vol 1")),
                )
                assertEquals(stored.memo, fixture.chapters.getChapterById(chapter.id)!!.memo)
            }
        }
    }

    @Test
    fun `lazy page sync updates metadata without touching the neighbor page or other work`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work()
            val otherWork = fixture.work(work.url + "/other")
            val neighbor = fixture.chapter(work, "/chapter/1", buildJsonObject { put("neighbor", "keep") })
            val oldMemo = SourceMetadata.mergeChapter(
                buildJsonObject { put("user", "keep") },
                SourceMetadata.Chapter(scanlators = listOf("A,B"), contentType = "mixed"),
            )
            val current = fixture.chapter(work, "/chapter/2/", oldMemo)
            val other = fixture.chapter(otherWork, current.url, buildJsonObject { put("other", "keep") })
            fixture.structure.replaceSnapshot(
                work.id,
                NovelStructureSnapshot(
                    NovelLayout.PAGED,
                    2,
                    listOf(
                        NovelSection("1", 1, null, null, listOf(neighbor.id)),
                        NovelSection("2", 2, null, null, listOf(current.id)),
                    ),
                ),
            )
            fixture.sync().awaitPage(
                listOf(
                    current.toSChapter().apply {
                        memo = SourceMetadata.mergeChapter(
                            empty,
                            SourceMetadata.Chapter(cover = "", contentType = "image"),
                        )
                    },
                ),
                work,
                mockk<Source> { every { id } returns work.source },
                "2",
            )
            val stored = fixture.chapters.getChapterById(current.id)!!
            assertEquals("image", SourceMetadata.chapter(stored.memo)?.contentType)
            assertEquals("", SourceMetadata.chapter(stored.memo)?.cover)
            assertEquals(listOf("A,B"), SourceMetadata.chapter(stored.memo)?.scanlators)
            assertEquals(oldMemo["user"], stored.memo["user"])
            assertEquals(current.read, stored.read)
            assertEquals(current.bookmark, stored.bookmark)
            assertEquals(current.lastPageRead, stored.lastPageRead)
            assertEquals(neighbor, fixture.chapters.getChapterById(neighbor.id))
            assertEquals(other, fixture.chapters.getChapterById(other.id))
            assertFalse(fixture.structure.get(work.id)!!.chapterIds("1").isEmpty())
        }
    }
}
