@file:Suppress("ktlint:standard:filename")

package tachiyomi.data.novel

import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.source.model.SourceMetadata

class ChapterThumbnailPersistenceTest {
    @Test
    fun `thumbnail column persists independently of legacy memo and partial reading writes`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work()
            val legacy = SourceMetadata.mergeChapter(
                buildJsonObject { put("user", "keep") },
                SourceMetadata.Chapter(cover = "https://old.example/ignored.webp"),
            )
            val chapter = fixture.chapter(work, "//chapter//1#raw", legacy)
            assertNull(fixture.chapters.getChapterById(chapter.id)!!.thumbnail)
            val image = ChapterThumbnail("https://source.example/new.webp", 1.7)
            fixture.chapters.update(ChapterUpdate(chapter.id, thumbnail = image, updateThumbnail = true))
            fixture.chapters.update(ChapterUpdate(chapter.id, lastPageRead = 59))
            val stored = fixture.chapters.getChapterById(chapter.id)!!
            assertEquals(image, stored.thumbnail)
            assertEquals(59L, stored.lastPageRead)
            assertEquals(legacy, stored.memo)
            assertEquals(chapter.url, stored.url)
            fixture.chapters.update(ChapterUpdate(chapter.id, updateThumbnail = true))
            assertNull(fixture.chapters.getChapterById(chapter.id)!!.thumbnail)
        }
    }

    @Test
    fun `flat and volume refresh replace and clear images while preserving user state`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            for (layout in listOf(NovelLayout.FLAT, NovelLayout.VOLUME)) {
                val work = fixture.work("/$layout")
                val original = fixture.chapter(work, "//chapter/$layout/#raw")
                val source = mockk<Source> { every { id } returns work.source }
                for (url in listOf("https://source.example/a.webp", "https://source.example/b.webp", null)) {
                    val incoming = original.toSChapter().apply { thumbnail = url?.let { SChapter.Thumbnail(it, 1.8) } }
                    fixture.sync().await(
                        listOf(incoming),
                        work,
                        source,
                        novelStructureOverride = NovelStructure(layout, 0, mapOf(original.url to "Volume 1")),
                    )
                    val stored = fixture.chapters.getChapterById(original.id)!!
                    assertEquals(url?.let { ChapterThumbnail(it, 1.8) }, stored.thumbnail)
                    assertEquals(original.read, stored.read)
                    assertEquals(original.bookmark, stored.bookmark)
                    assertEquals(original.lastPageRead, stored.lastPageRead)
                }
            }
        }
    }

    @Test
    fun `lazy page reconciliation also replaces and clears thumbnails without resetting progress`() = runBlocking {
        SourceMetadataSqlFixture.create().use { fixture ->
            val work = fixture.work()
            val original = fixture.chapter(work, "//page/1#raw")
            fixture.structure.replace(
                work.id,
                NovelStructure(NovelLayout.PAGED, 2, mapOf(original.url to "1")),
                listOf(original),
            )
            for (image in listOf(ChapterThumbnail("https://source.example/page.webp", 1.5), null)) {
                fixture.structure.reconcilePage(
                    work.id,
                    "1",
                    listOf(original.copy(thumbnail = image, read = false, lastPageRead = 0)),
                )
                val stored = fixture.chapters.getChapterById(original.id)!!
                assertEquals(image, stored.thumbnail)
                assertTrue(stored.read)
                assertEquals(original.lastPageRead, stored.lastPageRead)
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `backup protobuf preserves thumbnail URL and aspect ratio and old backups default to none`() {
        val backup =
            BackupChapter(
                "//chapter/#raw",
                "Chapter",
                thumbnailUrl = "https://source.example/image.webp",
                thumbnailAspectRatio = 1.6,
            )
        val restored = ProtoBuf.decodeFromByteArray<BackupChapter>(ProtoBuf.encodeToByteArray(backup)).toChapterImpl()
        assertEquals(ChapterThumbnail(backup.thumbnailUrl!!, 1.6), restored.thumbnail)
        assertEquals("//chapter/#raw", restored.url)
        assertNull(BackupChapter("old", "Old chapter").toChapterImpl().thumbnail)
    }

    @Test
    fun `Mihon thumbnail ratios default and clamp at the native persistence boundary`() {
        assertEquals(1.0, ChapterThumbnail.of("image")!!.aspectRatio)
        assertEquals(0.5, ChapterThumbnail.of("image", 0.2)!!.aspectRatio)
        assertEquals(2.0, ChapterThumbnail.of("image", 3.0)!!.aspectRatio)
        assertEquals(1.0, ChapterThumbnail.of("image", Double.NaN)!!.aspectRatio)
        assertNull(ChapterThumbnail.of(" "))
    }
}
