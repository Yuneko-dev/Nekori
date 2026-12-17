package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.ChapterContent
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.source.local.LocalNovelSource
import tachiyomi.source.model.SourceMetadata

class ContentTypeCapabilitiesTest {

    private val allTypes = listOf(
        ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
        ContentTypeCapabilities.CONTENT_TYPE_MIXED,
        ContentTypeCapabilities.CONTENT_TYPE_IMAGE,
        ContentTypeCapabilities.CONTENT_TYPE_VIDEO,
    )

    @Test
    fun `SourceMetadata workContentType reads valid string in O(1) without decoding sibling fields`() {
        assertNull(SourceMetadata.workContentType(JsonObject(emptyMap())))

        for (type in allTypes) {
            val memo = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(contentType = type))
            assertEquals(type, SourceMetadata.workContentType(memo))
        }

        // Ignores malformed unrelated fields (does not decode full Work object)
        val withBadSibling = buildJsonObject {
            put(
                SourceMetadata.WORK_KEY,
                buildJsonObject {
                    put("contentType", "image")
                    put("ratingOutOfFive", "not-a-number")
                    put("authors", 42)
                },
            )
        }
        assertEquals("image", SourceMetadata.workContentType(withBadSibling))

        // Rejects invalid string or non-string contentType
        val invalidString = buildJsonObject {
            put(SourceMetadata.WORK_KEY, buildJsonObject { put("contentType", "audio") })
        }
        assertNull(SourceMetadata.workContentType(invalidString))

        val nonString = buildJsonObject {
            put(SourceMetadata.WORK_KEY, buildJsonObject { put("contentType", JsonPrimitive(123)) })
        }
        assertNull(SourceMetadata.workContentType(nonString))
    }

    @Test
    fun `ChapterContent fromLegacy inherits defaultContentType cleanly`() {
        val plainHtml = "<p>Hello</p>"
        val videoMetaHtml = """<meta name="nekori-chapter-type" content="video"><video></video>"""

        assertEquals("novel", ChapterContent.fromLegacy(plainHtml).type)
        assertEquals("novel", ChapterContent.fromLegacy(plainHtml, "novel").type)
        assertEquals("video", ChapterContent.fromLegacy(videoMetaHtml, null).type)
        assertEquals("video", ChapterContent.fromLegacy(videoMetaHtml, "novel").type)

        assertEquals("image", ChapterContent.fromLegacy(plainHtml, "image").type)
        assertEquals("image", ChapterContent.fromLegacy(videoMetaHtml, "image").type)

        assertEquals("video", ChapterContent.fromLegacy(plainHtml, "video").type)
        assertEquals("video", ChapterContent.fromLegacy(videoMetaHtml, "video").type)

        assertEquals("mixed", ChapterContent.fromLegacy(plainHtml, "mixed").type)
        assertEquals("video", ChapterContent.fromLegacy(videoMetaHtml, "mixed").type)
    }

    @Test
    fun `resolvePluginContentType and resolveWorkContentType follow 3-tier precedence`() {
        val imageMemo = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(contentType = "image"))
        val novelMemo = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(contentType = "novel"))
        val emptyMemo = JsonObject(emptyMap())

        // Local source is always novel regardless of memo
        val local = mockk<Source> { every { id } returns LocalNovelSource.ID }
        assertEquals("novel", ContentTypeCapabilities.resolvePluginContentType(local))
        assertEquals("novel", ContentTypeCapabilities.resolveWorkContentType(local, imageMemo))

        // Non-mixed plugin always wins over stale memo
        val imageSource = mockk<JsSource> {
            every { id } returns 10L
            every { defaultContentType } returns "image"
        }
        assertEquals("image", ContentTypeCapabilities.resolvePluginContentType(imageSource))
        assertEquals("image", ContentTypeCapabilities.resolveWorkContentType(imageSource, novelMemo))
        assertEquals("image", ContentTypeCapabilities.resolveWorkContentType(imageSource, emptyMemo))

        // Mixed plugin defers to work memo, else defaults to mixed
        val mixedSource = mockk<JsSource> {
            every { id } returns 20L
            every { defaultContentType } returns "mixed"
        }
        assertEquals("mixed", ContentTypeCapabilities.resolvePluginContentType(mixedSource))
        assertEquals("novel", ContentTypeCapabilities.resolveWorkContentType(mixedSource, novelMemo))
        assertEquals("image", ContentTypeCapabilities.resolveWorkContentType(mixedSource, imageMemo))
        assertEquals("mixed", ContentTypeCapabilities.resolveWorkContentType(mixedSource, emptyMemo))

        // Null/unknown source uses memo if present, else novel
        assertEquals("novel", ContentTypeCapabilities.resolvePluginContentType(null))
        assertEquals("image", ContentTypeCapabilities.resolveWorkContentType(null, imageMemo))
        assertEquals("novel", ContentTypeCapabilities.resolveWorkContentType(null, emptyMemo))
    }

    @Test
    fun `work-level 2-class rules allow only novel works`() {
        for (type in allTypes) {
            val expected = type == ContentTypeCapabilities.CONTENT_TYPE_NOVEL
            assertEquals(expected, ContentTypeCapabilities.isNovelWork(type), "isNovelWork($type)")
            assertEquals(expected, ContentTypeCapabilities.allowsInfiniteScroll(type), "allowsInfiniteScroll($type)")
            assertEquals(expected, ContentTypeCapabilities.allowsAutoScroll(type), "allowsAutoScroll($type)")
            assertEquals(expected, ContentTypeCapabilities.allowsEditChapter(type), "allowsEditChapter($type)")
            assertEquals(expected, ContentTypeCapabilities.allowsEpubExport(type), "allowsEpubExport($type)")
            assertEquals(expected, ContentTypeCapabilities.allowsWordCount(type), "allowsWordCount($type)")
            assertEquals(
                expected,
                ContentTypeCapabilities.allowsCrossChapterSearch(type),
                "allowsCrossChapterSearch($type)",
            )
            assertEquals(expected, ContentTypeCapabilities.allowsBatchTranslate(type), "allowsBatchTranslate($type)")
        }
    }

    @Test
    fun `chapter-level 4-class rules match exact Model X capability matrix`() {
        for (type in allTypes) {
            val nonVideo = type != ContentTypeCapabilities.CONTENT_TYPE_VIDEO
            val novelOnly = type == ContentTypeCapabilities.CONTENT_TYPE_NOVEL
            val textCapable =
                type == ContentTypeCapabilities.CONTENT_TYPE_NOVEL ||
                    type == ContentTypeCapabilities.CONTENT_TYPE_MIXED

            assertEquals(nonVideo, ContentTypeCapabilities.allowsPagination(type), "allowsPagination($type)")
            assertEquals(
                nonVideo,
                ContentTypeCapabilities.allowsShortChapterMarkRead(type),
                "allowsShortChapterMarkRead($type)",
            )
            assertEquals(nonVideo, ContentTypeCapabilities.allowsProgressSlider(type), "allowsProgressSlider($type)")
            assertEquals(
                nonVideo,
                ContentTypeCapabilities.allowsVolumeKeyNavigation(type),
                "allowsVolumeKeyNavigation($type)",
            )
            assertEquals(
                nonVideo,
                ContentTypeCapabilities.allowsScrollProgressEvents(type),
                "allowsScrollProgressEvents($type)",
            )
            assertEquals(nonVideo, ContentTypeCapabilities.allowsScrollToTop(type), "allowsScrollToTop($type)")
            assertEquals(nonVideo, ContentTypeCapabilities.allowsSwipeNavigation(type), "allowsSwipeNavigation($type)")

            assertEquals(novelOnly, ContentTypeCapabilities.allowsTts(type), "allowsTts($type)")
            assertEquals(novelOnly, ContentTypeCapabilities.allowsQuotes(type), "allowsQuotes($type)")
            assertEquals(
                novelOnly,
                ContentTypeCapabilities.allowsNovelTextTransforms(type),
                "allowsNovelTextTransforms($type)",
            )

            assertEquals(
                textCapable,
                ContentTypeCapabilities.allowsChapterTranslate(type),
                "allowsChapterTranslate($type)",
            )
            assertEquals(textCapable, ContentTypeCapabilities.allowsSummary(type), "allowsSummary($type)")
            assertEquals(textCapable, ContentTypeCapabilities.allowsFindInChapter(type), "allowsFindInChapter($type)")
        }
    }

    @Test
    fun `allowsAutoDownloadWhileReading blocks video works, mixed works, and video chapters`() {
        for (work in allTypes) {
            for (chapter in allTypes) {
                val expected = work != "video" && work != "mixed" && chapter != "video"
                assertEquals(
                    expected,
                    ContentTypeCapabilities.allowsAutoDownloadWhileReading(work, chapter),
                    "allowsAutoDownloadWhileReading($work, $chapter)",
                )
            }
        }
    }

    @Test
    fun `3-tier validation enforces plugin-work-chapter narrowing invariant`() {
        // Non-mixed plugin: only exact match allowed for work & chapter
        for (plugin in listOf("novel", "image", "video")) {
            for (candidate in allTypes) {
                assertEquals(
                    candidate == plugin,
                    ContentTypeCapabilities.isAllowedWorkContentType(candidate, plugin),
                    "work($candidate, plugin=$plugin)",
                )
                assertEquals(
                    candidate == plugin,
                    ContentTypeCapabilities.isAllowedChapterContentType(candidate, plugin, null),
                    "chapter($candidate, plugin=$plugin, work=null)",
                )
                assertEquals(
                    candidate == plugin,
                    ContentTypeCapabilities.isAllowedChapterContentType(candidate, plugin, plugin),
                    "chapter($candidate, plugin=$plugin, work=$plugin)",
                )
            }
        }

        // Mixed plugin: work can be any valid type
        for (candidate in allTypes) {
            assertTrue(ContentTypeCapabilities.isAllowedWorkContentType(candidate, "mixed"))
            assertTrue(ContentTypeCapabilities.isAllowedChapterContentType(candidate, "mixed", null))
        }

        // Mixed plugin with explicit narrow work type: chapter must match work type
        for (narrowWork in listOf("novel", "image", "video")) {
            for (chapter in allTypes) {
                assertEquals(
                    chapter == narrowWork,
                    ContentTypeCapabilities.isAllowedChapterContentType(chapter, "mixed", narrowWork),
                    "chapter($chapter, plugin=mixed, work=$narrowWork)",
                )
            }
        }

        // Mixed plugin with explicit mixed work type: allows mixed/image/video, forbids novel
        assertFalse(ContentTypeCapabilities.isAllowedChapterContentType("novel", "mixed", "mixed"))
        assertTrue(ContentTypeCapabilities.isAllowedChapterContentType("mixed", "mixed", "mixed"))
        assertTrue(ContentTypeCapabilities.isAllowedChapterContentType("image", "mixed", "mixed"))
        assertTrue(ContentTypeCapabilities.isAllowedChapterContentType("video", "mixed", "mixed"))

        // Invalid values always rejected
        assertFalse(ContentTypeCapabilities.isAllowedWorkContentType("unknown", "mixed"))
        assertFalse(ContentTypeCapabilities.isAllowedChapterContentType("unknown", "mixed", null))
        assertFalse(ContentTypeCapabilities.isAllowedChapterContentType("novel", "unknown", null))
    }
}
