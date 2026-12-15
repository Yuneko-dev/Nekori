package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HtmlUtilsImagesTest {

    private fun render(html: String, target: RenderTarget) = HtmlUtils.sanitizeForRender(
        html,
        target = target,
        keepEmbeddedCss = true,
        keepEmbeddedJs = false,
        blockMedia = false,
    )

    private fun img(html: String) = Jsoup.parseBodyFragment(html).selectFirst("img")!!

    @Test
    fun `lazy data-src replaces a placeholder src`() {
        val el = img("""<img src="/img/placeholder.gif" data-src="https://x.com/real.png">""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(el))
        assertEquals("https://x.com/real.png", el.attr("src"))
    }

    @Test
    fun `lazy data-src fills a missing src`() {
        val el = img("""<img data-lazy-src="https://x.com/real.png">""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(el))
        assertEquals("https://x.com/real.png", el.attr("src"))
    }

    @Test
    fun `a real src is never replaced`() {
        val el = img("""<img src="https://x.com/a.png" data-src="https://x.com/b.png">""")
        assertFalse(ChapterHtmlBaseAndSafelist.promoteLazySource(el))
        assertEquals("https://x.com/a.png", el.attr("src"))
    }

    @Test
    fun `lazy images render in both targets`() {
        val html = """<img src="data:image/gif;base64,R0lGOD" data-src="https://x.com/real.png">"""
        for (target in RenderTarget.entries) {
            assertTrue(render(html, target).contains("""src="https://x.com/real.png""""), target.name)
        }
    }

    @Test
    fun `the web address survives sanitizing`() {
        val html = """<img data-td-original="https://x.com/a.png" src="tsundoku-novel-image://image_0.png">"""
        for (target in RenderTarget.entries) {
            assertTrue(render(html, target).contains("data-td-original"), target.name)
        }
    }

    @Test
    fun `lazy attributes resolve against base`() {
        val html = """<base href="https://cdn.com/i/"><img data-lazy-src="p.jpg">"""
        assertTrue(render(html, RenderTarget.WEB_VIEW).contains("""src="https://cdn.com/i/p.jpg""""))
    }

    @Test
    fun `svg xlink href resolves against base in WebView`() {
        val html = """<base href="https://cdn.com/a/"><svg><image xlink:href="p.jpg"/></svg>"""
        assertTrue(render(html, RenderTarget.WEB_VIEW).contains("""xlink:href="https://cdn.com/a/p.jpg""""))
    }

    @Test
    fun `a downloaded image isn't replaced by its web sizes`() {
        val saved = img("""<img src="tsundoku-novel-image://image_0.jpg" data-srcset="https://x.com/a.jpg 800w">""")
        assertFalse(ChapterHtmlBaseAndSafelist.promoteLazySource(saved))
        val local = img("""<img src="tsundoku-novel-image://a.jpg" data-srcset="tsundoku-novel-image://b.jpg 2x">""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(local))
    }

    @Test
    fun `a transparent srcset gives way to the lazy sizes`() {
        val attrs = """srcset="data:image/gif;base64,R0lG" data-srcset="https://x.com/a.jpg 300w""""
        val online = img("""<img src="https://x.com/a.jpg" $attrs>""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(online))
        assertEquals("https://x.com/a.jpg 300w", online.attr("srcset"))
        val saved = img("""<img src="tsundoku-novel-image://image_0.jpg" $attrs>""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(saved))
        assertFalse(saved.hasAttr("srcset"))
    }

    @Test
    fun `inline lazy sizes don't cost the chapter its saved images`() {
        val html = """<img src="https://x.com/a.jpg" data-srcset="data:image/png;base64,AA">""" +
            """<img src="tsundoku-novel-image://image_0.jpg">"""
        for (target in RenderTarget.entries) {
            assertTrue(render(html, target).contains("tsundoku-novel-image://image_0.jpg"), target.name)
        }
    }

    @Test
    fun `a transparent srcset is dropped without lazy sizes`() {
        val gif = "data:image/gif;base64,R0lG"
        val saved =
            img("""<img src="tsundoku-novel-image://a.jpg" srcset="$gif" data-lazy-src="https://x.com/a.jpg">""")
        assertTrue(ChapterHtmlBaseAndSafelist.promoteLazySource(saved))
        assertFalse(saved.hasAttr("srcset"))
        assertFalse(ChapterHtmlBaseAndSafelist.promoteLazySource(saved))
        val inline = img("""<img src="https://x.com/a.jpg" srcset="$gif">""")
        assertFalse(ChapterHtmlBaseAndSafelist.promoteLazySource(inline))
    }
}
