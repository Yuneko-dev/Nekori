package eu.kanade.tachiyomi.jsplugin.source

import eu.kanade.domain.chapter.model.copyFromSChapter
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.copyFrom
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SChapter
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.model.SourceMetadata

class SourceMetadataAdapterTest {
    @Test
    fun `canonical adapter projects raw arrays rating and hints without authored extras`() {
        val result = Json.parseToJsonElement(
            """{"path":"//raw//#x/","title":" &amp; title ","authors":[" A,B "," A,B "],"genres":[],"ratingOutOfFive":0,"contentType":"mixed","status":"STUB","forbidden":{"private":"no"}}""",
        ).jsonObject
        val metadata = canonicalWorkMetadata(result)
        assertEquals(" &amp; title ", metadata.title)
        assertEquals(listOf(" A,B ", " A,B "), metadata.authors)
        assertEquals(emptyList<String>(), metadata.genres)
        assertEquals(0.0, metadata.ratingOutOfFive)
        val memo = SourceMetadata.mergeWork(JsonObject(emptyMap()), metadata)
        assertEquals(setOf(SourceMetadata.WORK_KEY), memo.keys)
        assertEquals(
            setOf("title", "authors", "genres", "ratingOutOfFive", "contentType", "status"),
            memo[SourceMetadata.WORK_KEY]!!.jsonObject.keys,
        )
    }

    @Test
    fun `canonical chapter metadata preserves raw resource spelling and number precision`() {
        val result = Json.parseToJsonElement(
            """{"title":"Title","cover":"//cover//x#tail/","scanlators":["A, B","A, B"],"number":12.123456789,"releasedAt":"2026-12-12T01:02:03.004+07:00","page":" Vol 1 "}""",
        ).jsonObject
        val metadata = canonicalChapterMetadata(result)
        assertEquals("//cover//x#tail/", metadata.cover)
        assertEquals(12.123456789, metadata.number)
        assertEquals(listOf("A, B", "A, B"), metadata.scanlators)
        assertEquals(" Vol 1 ", metadata.page)
    }

    @Test
    fun `canonical chapter date label never becomes a timestamp`() {
        val result = Json.parseToJsonElement("""{"title":"Chapter","releaseLabel":"Last winter"}""").jsonObject
        val metadata = canonicalChapterMetadata(result)
        assertEquals("Last winter", metadata.releaseLabel)
        assertEquals(null, metadata.releasedAt)
    }

    @Test
    fun `malformed canonical values reject rather than becoming omission`() {
        for (raw in listOf(
            """{"authors":null}""",
            """{"authors":[0]}""",
            """{"ratingOutOfFive":"0"}""",
            """{"contentType":"bad"}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                canonicalWorkMetadata(Json.parseToJsonElement(raw).jsonObject)
            }
        }
    }

    @Test
    fun `native source domain and download round trips retain owning raw identities and metadata`() {
        val workMemo = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(contentType = "mixed"))
        val chapterMemo = SourceMetadata.mergeChapter(
            JsonObject(emptyMap()),
            SourceMetadata.Chapter(contentType = "image"),
        )
        val work = Manga.create().copy(id = 71L, url = "//work//#x/", source = 991L, memo = workMemo)
        assertEquals(workMemo, work.toSManga().memo)
        val source = SChapter.create().apply {
            url = "/chapter//#y/"
            name = "Title"
            memo = chapterMemo
        }
        val chapter = Chapter.create().copyFromSChapter(source).copy(id = 72L, mangaId = work.id)
        assertEquals(chapterMemo, chapter.toSChapter().memo)
        val restored = Download.from(work, chapter, mockk<CatalogueSource>()).toDomainChapter()
        assertEquals(chapter.url, restored.url)
        assertEquals(chapterMemo, restored.memo)
        assertEquals(
            SourceMetadata.ContentHints("mixed", "image"),
            SourceMetadata.contentHints(workMemo, restored.memo),
        )
    }

    @Test
    fun `native work copy merges source patch without replacing local custom memo`() {
        val localMemo = SourceMetadata.mergeWork(
            buildJsonObject { put("customInfo", buildJsonObject { put("author", "user") }) },
            SourceMetadata.Work(genres = listOf("keep,raw")),
        )
        val local = Manga.create().copy(url = "//raw//#tail/", memo = localMemo)
        val incoming = eu.kanade.tachiyomi.source.model.SManga.create().apply {
            url = "not the saved identity"
            title = "Source"
            memo = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(ratingOutOfFive = 0.0))
        }
        val copied = local.copyFrom(incoming)
        assertEquals(local.url, copied.url)
        assertEquals(localMemo["customInfo"], copied.memo["customInfo"])
        assertEquals(listOf("keep,raw"), SourceMetadata.work(copied.memo)?.genres)
        assertEquals(0.0, SourceMetadata.work(copied.memo)?.ratingOutOfFive)
    }
}
