package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NovelWebViewChapterDirectivesTest {
    @Test
    fun `player bootstrap keeps raw next chapter names including empty and whitespace names`() {
        val video = VideoChapter(type = "video-file", url = "https://media.example/video.mp4")
        for (name in listOf("", " \t\r\n", " Source title ")) {
            val config = video.playerConfig(mode = "playback", nextChapterName = name)
            val nextChapter = config["video"]!!.jsonObject["nextChapter"]!!.jsonObject

            assertEquals(JsonPrimitive(name), nextChapter["name"])
        }

        val withoutNext = video.playerConfig(mode = "playback", nextChapterName = null)
        assertFalse(withoutNext["video"]!!.jsonObject.containsKey("nextChapter"))
    }

    @Test
    fun `offline local-video control data is adapted in memory only`() {
        val stored = """<meta name="lnreader-chapter-type" content="video">
            |<meta name="lnreader-video-local" content="video.mp4">
            |<button id="tsundoku-play-local-video">Play</button>
        """.trimMargin()
        val directives = NovelWebViewChapterDirectives.parse(stored)
        val adapted = directives.adaptLoadedHtml(stored)
        assertTrue(adapted.contains("id=\"nekori-play-local-video\""))
        assertTrue(stored.contains("id=\"tsundoku-play-local-video\""))
        assertEquals("video.mp4", directives.localVideo)
        assertEquals(stored, NovelWebViewChapterDirectives().adaptLoadedHtml(stored))
    }

    @Test
    fun `canonical offline media is decoded into typed player data`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """<meta name="nekori-chapter-type" content="video">
                <meta name="nekori-video-mode" content="direct">
                <meta name="nekori-video-type" content="mpd">
                <meta name="nekori-video-url" content="https://media.example/stream.mpd">
                <meta name="nekori-video-poster" content="cover.jpg">
                <meta name="nekori-video-thumbnails" content="thumbs.vtt">""",
        )
        assertEquals("mpd", directives.video?.type)
        assertEquals("https://media.example/stream.mpd", directives.video?.url)
        assertEquals("cover.jpg", directives.video?.poster)
        assertEquals("thumbs.vtt", directives.video?.thumbnailsVtt)
    }

    @Test
    fun `legacy local stubs reject directory and null filenames`() {
        listOf(".", "..", "folder/video.mp4", "video\\file.mp4").forEach { name ->
            val directives = NovelWebViewChapterDirectives.parse(
                """<meta name="lnreader-chapter-type" content="video"><meta name="lnreader-video-local" content="$name">""",
            )
            assertNull(directives.localVideo)
        }
    }

    @Test
    fun checkpointPolicyComesFromStructuredContent() {
        val content = eu.kanade.tachiyomi.source.model.ChapterContent(
            state = "checkpoint",
            type = "novel",
            html = "<div>Captcha</div>",
            noCache = true,
            noPrefetch = true,
            checkpointMessage = "Solve & retry",
        )
        val directives = NovelWebViewChapterDirectives.fromContent(content)
        assertTrue(directives.checkpoint)
        assertTrue(directives.noCache)
        assertTrue(directives.noPrefetch)
        assertEquals("", directives.metadataHtml)
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            content.requireDownloadable()
        }
        val ready = content.copy(state = "ready")
        ready.requireDownloadable()
        ready.copy(noCache = false).requireDownloadable()
    }

    @Test
    fun videoTypeDoesNotRequireAnHtmlMarker() {
        val content = eu.kanade.tachiyomi.source.model.ChapterContent(type = "video", html = "<div>Player</div>")
        assertTrue(NovelWebViewChapterDirectives.fromContent(content).isVideo)
        assertEquals("", NovelWebViewChapterDirectives.fromContent(content).metadataHtml)
    }

    @Test
    fun `markers and direct video metadata are parsed from top level html`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta id="no-cache-marker">
                <meta id="no-prefetch-marker">
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-mode" content="direct">
                <meta name="lnreader-video-type" content="m3u8">
                <meta name="lnreader-video-url" content="https://media.example/video.m3u8">
                <meta name="lnreader-video-poster" content="https://media.example/poster.jpg">
                <meta name="lnreader-video-thumbnails" content="https://media.example/thumbs.vtt">
                <meta name="lnreader-debug-mode" content="true">
                <meta name="lnreader-player-type" content="html5">
                <meta id="lnreader-video-disable-progress">
            """.trimIndent(),
        )

        assertTrue(directives.noCache)
        assertTrue(directives.noPrefetch)
        assertFalse(directives.video?.directIframe == true)
        assertTrue(directives.video?.disableProgress == true)
        assertTrue(directives.metadataHtml.contains("no-prefetch-marker"))
        assertTrue(directives.metadataHtml.contains("https://media.example/video.m3u8"))
        assertTrue(directives.metadataHtml.contains("https://media.example/poster.jpg"))
        assertTrue(directives.metadataHtml.contains("https://media.example/thumbs.vtt"))
    }

    @Test
    fun `local video filename is parsed independently of online video fields`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-local" content="video.mkv">
            """.trimIndent(),
        )

        assertEquals("video.mkv", directives.localVideo)
        assertNull(directives.video)
        assertTrue(directives.metadataHtml.contains("lnreader-video-local"))
    }

    @Test
    fun `text chapter has no video directives`() {
        val directives = NovelWebViewChapterDirectives.parse("<p>Chapter text</p>")

        assertFalse(directives.noCache)
        assertFalse(directives.noPrefetch)
        assertNull(directives.video)
        assertNull(directives.localVideo)
        assertEquals("", directives.metadataHtml)
    }

    @Test
    fun `unknown direct video type is retained without a playable type`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-mode" content="direct">
                <meta name="lnreader-video-type" content="unsafe-player">
                <meta name="lnreader-video-url" content="javascript:alert(1)">
            """.trimIndent(),
        )

        assertTrue(directives.video != null)
        assertTrue(directives.metadataHtml.contains("lnreader-video-type"))
    }

    @Test
    fun `direct video with a blank url cannot reach the player`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-mode" content="direct">
                <meta name="lnreader-video-type" content="video-file">
                <meta name="lnreader-video-url" content="">
            """.trimIndent(),
        )

        assertFalse(directives.metadataHtml.contains("lnreader-video-url"))
    }

    @Test
    fun `mpd is the only accepted DASH type`() {
        fun parseWithType(type: String, url: String) = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-mode" content="direct">
                <meta name="lnreader-video-type" content="$type">
                <meta name="lnreader-video-url" content="$url">
            """.trimIndent(),
        )

        val playable = parseWithType("mpd", "https://media.example/manifest.mpd")
        assertTrue(playable.metadataHtml.contains("https://media.example/manifest.mpd"))

        // Only a whitelisted type gets its unusable url stripped, so a blank url separates the two:
        // `mpd` is recognized and cleaned up, `dash` falls through as an unknown type. core-player.js
        // maps `mpd` alone, and accepting `dash` here would strand it at playback.
        assertFalse(parseWithType("mpd", "").metadataHtml.contains("lnreader-video-url"))
        assertTrue(parseWithType("dash", "").metadataHtml.contains("lnreader-video-url"))
    }

    @Test
    fun `recognized metadata is rebuilt without unrelated attributes`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video" http-equiv="refresh">
                <meta name="lnreader-video-mode" content="lazy" onload="alert(1)">
            """.trimIndent(),
        )

        assertTrue(directives.metadataHtml.contains("lnreader-chapter-type"))
        assertFalse(directives.metadataHtml.contains("http-equiv"))
        assertFalse(directives.metadataHtml.contains("onload"))
    }

    @Test
    fun `direct iframe only accepts an http url`() {
        val directives = NovelWebViewChapterDirectives.parse(
            """
                <meta name="lnreader-chapter-type" content="video">
                <meta name="lnreader-video-mode" content="direct">
                <meta name="lnreader-video-type" content="iframe">
                <meta name="lnreader-video-url" content="javascript:alert(1)">
            """.trimIndent(),
        )

        assertTrue(directives.video?.directIframe == true)
        assertFalse(directives.metadataHtml.contains("lnreader-video-url"))
    }

    @Test
    fun `checkpoint video chapter does not construct VideoChapter or localVideo`() {
        val content = eu.kanade.tachiyomi.source.model.ChapterContent(
            state = "checkpoint",
            type = "video",
            html = """
                <meta name="nekori-video-mode" content="direct">
                <meta name="nekori-video-type" content="m3u8">
                <meta name="nekori-video-url" content="https://media.example/video.m3u8">
                <meta name="nekori-video-local" content="video.mp4">
                <div>Solve challenge</div>
            """.trimIndent(),
            noCache = true,
            noPrefetch = true,
            checkpointMessage = "Verify human",
        )
        val directives = NovelWebViewChapterDirectives.fromContent(content)
        assertTrue(directives.checkpoint)
        assertTrue(directives.noCache)
        assertTrue(directives.noPrefetch)
        assertFalse(directives.isVideo)
        assertNull(directives.video)
        assertNull(directives.localVideo)
        assertEquals("video", directives.contentType)
    }

    @Test
    fun `fromContent preserves all four canonical content types`() {
        for (type in listOf("novel", "mixed", "image", "video")) {
            val content = eu.kanade.tachiyomi.source.model.ChapterContent(type = type, html = "<p>Body</p>")
            val directives = NovelWebViewChapterDirectives.fromContent(content)
            assertEquals(type, directives.contentType)
            assertEquals(type == "video", directives.isVideo)
        }
    }

    @Test
    fun `ready local video promotes contentType to video`() {
        val content = eu.kanade.tachiyomi.source.model.ChapterContent(
            type = "novel",
            html = """<meta name="nekori-video-local" content="clip.mp4"><button>Play</button>""",
        )
        val directives = NovelWebViewChapterDirectives.fromContent(content)
        assertEquals("clip.mp4", directives.localVideo)
        assertNull(directives.video)
        assertEquals("video", directives.contentType)
        assertTrue(directives.isVideo)
    }
}
