package tachiyomi.domain.novel.model

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mihon.domain.manga.model.toDomainManga
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tachiyomi.source.model.SourceMetadata

class SourceMetadataTest {
    private val empty = JsonObject(emptyMap())

    @Test
    fun `source work snapshot keeps arrays raw status rating zero and exact text`() {
        val names = listOf(" A, B ", "a|b/c", " A, B ", "&amp;", "Sa\u0301ch")
        val patch = SourceMetadata.Work(
            title = " raw title ", cover = "//cover#raw/", summary = "<p>raw &amp;</p>", status = "Inactive",
            alternativeNames = names, authors = names, artists = names, genres = names,
            ratingOutOfFive = 0.0, contentType = "mixed",
        )
        val memo = SourceMetadata.mergeWork(empty, patch)
        assertEquals(patch, SourceMetadata.work(Json.parseToJsonElement(memo.toString()).jsonObject))
    }

    @Test
    fun `a supplied status replaces its earlier custom label without changing other source fields`() {
        val memo = SourceMetadata.mergeWork(
            empty,
            SourceMetadata.Work(title = "Title", status = "Unknown", statusLabel = "En curso"),
        )
        val first = SourceMetadata.work(memo)
        assertEquals("Unknown", first?.status)
        assertEquals("En curso", first?.statusLabel)
        val updated = SourceMetadata.work(SourceMetadata.mergeWork(memo, SourceMetadata.Work(status = "Completed")))
        assertEquals("Title", updated?.title)
        assertEquals("Completed", updated?.status)
        assertNull(updated?.statusLabel)
    }

    @Test
    fun `source chapter snapshot retains fractional number timezone spelling volume label and scanlators`() {
        val patch = SourceMetadata.Chapter(
            title = " title ",
            cover = "//images//x/#a",
            releasedAt = "2026-12-12T01:02:03.004+07:00",
            page = " Vol, 1 ",
            scanlators = listOf("A, B", "A, B", " x|y "),
            number = 123.123456789,
            contentType = "image",
        )
        val memo = SourceMetadata.mergeChapter(empty, patch)
        assertEquals(patch, SourceMetadata.chapter(Json.parseToJsonElement(memo.toString()).jsonObject))
    }

    @Test
    fun `a date label and an instant replace one another without losing other metadata`() {
        val date = "2026-12-12T01:02:03.004+07:00"
        val initial = SourceMetadata.mergeChapter(empty, SourceMetadata.Chapter(title = "Chapter", releasedAt = date))
        val labelled = SourceMetadata.mergeChapter(initial, SourceMetadata.Chapter(releaseLabel = "Last winter"))
        assertEquals("Last winter", SourceMetadata.chapter(labelled)?.releaseLabel)
        assertNull(SourceMetadata.chapter(labelled)?.releasedAt)
        assertEquals(labelled, SourceMetadata.mergeChapter(labelled, SourceMetadata.Chapter()))
        val restored = SourceMetadata.chapter(
            SourceMetadata.mergeChapter(labelled, SourceMetadata.Chapter(releasedAt = date)),
        )
        assertEquals("Chapter", restored?.title)
        assertEquals(date, restored?.releasedAt)
        assertNull(restored?.releaseLabel)
    }

    @Test
    fun `omission preserves while empty arrays empty covers and zero are supplied`() {
        val old = SourceMetadata.mergeWork(
            empty,
            SourceMetadata.Work(authors = listOf("old"), genres = listOf("keep"), ratingOutOfFive = 4.0),
        )
        assertEquals(old, SourceMetadata.mergeWork(old, SourceMetadata.Work()))
        val updated = SourceMetadata.work(
            SourceMetadata.mergeWork(
                old,
                SourceMetadata.Work(authors = emptyList(), cover = "", ratingOutOfFive = 0.0),
            ),
        )!!
        assertEquals(emptyList<String>(), updated.authors)
        assertEquals(listOf("keep"), updated.genres)
        assertEquals("", updated.cover)
        assertEquals(0.0, updated.ratingOutOfFive)
    }

    @Test
    fun `owned merges preserve all siblings and unknown owned members`() {
        val base = Json.parseToJsonElement(
            """{"customInfo":{"author":"user"},"sourceInfo":{},"plugin":{"x":[1,2]},"nekori.source.work.v1":{"future":{"raw":"keep"},"contentType":"mixed"}}""",
        ).jsonObject
        val merged = SourceMetadata.mergeWork(base, SourceMetadata.Work(authors = listOf("new")))
        for (key in listOf("customInfo", "sourceInfo", "plugin")) assertEquals(base[key], merged[key])
        assertEquals(
            base[SourceMetadata.WORK_KEY]!!.jsonObject["future"],
            merged[SourceMetadata.WORK_KEY]!!.jsonObject["future"],
        )
        assertEquals("mixed", SourceMetadata.work(merged)?.contentType)
        assertEquals(listOf("new"), SourceMetadata.work(merged)?.authors)
    }

    @Test
    fun `malformed reads never repair raw stored JSON or coerce strings and numbers`() {
        for (value in listOf(
            "false",
            "[]",
            "null",
            """{"ratingOutOfFive":"0"}""",
            """{"authors":[1]}""",
            """{"contentType":"bogus"}""",
        )) {
            val memo = buildJsonObject { put(SourceMetadata.WORK_KEY, Json.parseToJsonElement(value)) }
            val before = memo.toString()
            assertNull(SourceMetadata.work(memo))
            assertEquals(before, memo.toString())
        }
        assertNull(SourceMetadata.chapter(buildJsonObject { put(SourceMetadata.CHAPTER_KEY, JsonPrimitive("bad")) }))
    }

    @Test
    fun `invalid constructed numeric and type hints reject without copying values to error messages`() {
        assertThrows(IllegalArgumentException::class.java) { SourceMetadata.Work(ratingOutOfFive = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { SourceMetadata.Work(ratingOutOfFive = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { SourceMetadata.Chapter(number = Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { SourceMetadata.ContentHints(chapterContentType = "other") }
    }

    @Test
    fun `source copy and domain mapper preserve source memo and raw identity`() {
        val memo = SourceMetadata.mergeWork(empty, SourceMetadata.Work(contentType = "video", authors = listOf("a,b")))
        val source = SManga.create().apply {
            url = " //raw//work/#tail/ "
            title = "Title"
            this.memo = memo
        }
        val copied = source.copy()
        val domain = copied.toDomainManga(991L, true)
        assertEquals(source.url, domain.url)
        assertEquals(memo, domain.memo)
        assertEquals(SourceMetadata.work(memo), domain.sourceMetadata)
        val originalChapter = SChapter.create().apply {
            url = "//raw//chapter/#end/"
            name = "Chapter"
            this.memo = SourceMetadata.mergeChapter(empty, SourceMetadata.Chapter(scanlators = listOf("x,y")))
        }
        val copiedChapter = SChapter.create().also { it.copyFrom(originalChapter) }
        assertEquals(originalChapter.url, copiedChapter.url)
        assertEquals(originalChapter.memo, copiedChapter.memo)
    }

    @Test
    fun `content hints do not resolve response precedence or fabricate novel for missing metadata`() {
        assertEquals(SourceMetadata.ContentHints(), SourceMetadata.contentHints(empty, empty))
        val work = SourceMetadata.mergeWork(empty, SourceMetadata.Work(contentType = "mixed"))
        val chapter = SourceMetadata.mergeChapter(empty, SourceMetadata.Chapter(contentType = "image"))
        assertEquals(SourceMetadata.ContentHints("mixed", "image"), SourceMetadata.contentHints(work, chapter))
    }
}
