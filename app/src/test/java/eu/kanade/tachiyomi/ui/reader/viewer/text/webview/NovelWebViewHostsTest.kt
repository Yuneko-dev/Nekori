package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class NovelWebViewHostsTest {

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://nekori.reader/",
            "http://nekori.reader/missing.png",
            "HTTPS://NEKORI.READER/assets/reader.js",
            "https://NeKoRi.ReAdEr./missing.png",
            "https://nekori.reader:443/assets/reader.css",
            "http://nekori.reader:8080/missing.png",
            "https://user:password@nekori.reader/missing.png",
            "http://external.example@NEKORI.READER.:8443/missing.png",
            "https://nekori.background/image?id=selected.png",
            "http://nekori.background/other",
            "HTTPS://NEKORI.BACKGROUND./missing",
            "https://nekori.background:8443/missing",
            "https://user:password@nekori.background/missing",
            "https://img.nekori.reader/c1/cover.png",
            "http://img.nekori.reader/x/cover.png",
            "HTTPS://IMG.NEKORI.READER./c1/cover.png",
            "https://img.nekori.reader:443/c1/cover.png",
            "https://user:password@img.nekori.reader/c1/cover.png",
        ],
    )
    fun `owned parsed hosts stay local regardless of case dot port or user info`(url: String) {
        assertTrue(NovelWebViewHosts.isAppOwned(url), url)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://nekori.reader.evil.example/",
            "https://nekori.background.evil.example/",
            "https://evilnekori.reader/",
            "https://evilnekori.background/",
            "https://sub.nekori.reader/",
            "https://sub.nekori.background/",
            "https://nekori.reader-example/",
            "https://nekori.reader@external.example/",
            "https://nekori.background:password@external.example/",
            "https://external.example/nekori.reader/missing.png",
            "https://external.example/?url=https://nekori.background/image",
            "https://external.example/#https://nekori.reader/",
            "https://nekori.font/custom",
            "https://img.nekori.reader.evil.example/",
            "https://evilimg.nekori.reader/",
            "https://sub.img.nekori.reader/",
            "https://img.nekori.reader@external.example/",
            "https://external.example/img.nekori.reader/c1/a.png",
            "https://local.tsundoku.invalid/",
            "https://source.example/chapter/1",
            "http://127.0.0.1:8080/proxy?url=https://nekori.reader/",
        ],
    )
    fun `lookalikes external hosts and names appearing outside the host are not owned`(url: String) {
        assertFalse(NovelWebViewHosts.isAppOwned(url), url)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "not a URL",
            "https://",
            "#anchor",
            "/assets/reader.js",
            "//nekori.reader/assets/reader.js",
            "file://nekori.reader/missing.png",
            "content://nekori.background/image",
            "ftp://nekori.reader/missing.png",
            "tsundoku-novel-image://cover.png",
            "data:text/plain,https://nekori.reader/",
        ],
    )
    fun `non web schemes and unresolved paths are not classified as web hosts`(url: String) {
        assertFalse(NovelWebViewHosts.isAppOwned(url), url)
    }

    @Test
    fun `current document asset font and background routes share only the existing hosts`() {
        listOf(
            NovelWebViewChapterMeta.READER_DOCUMENT_BASE_URL,
            "https://nekori.reader/assets/reader.js",
            "https://nekori.reader/assets/reader.css",
            "https://nekori.reader/assets/skeleton.js",
            "https://nekori.reader/assets/hls.min.js",
            "https://nekori.reader/fonts/custom?v=1",
            NovelWebViewBackground.imageUrl("selected.png"),
            NovelWebViewImageCache.assetUrl(1L, "cover.png"),
        ).forEach { assertTrue(NovelWebViewHosts.isAppOwned(it), it) }
    }

    @Test
    fun `host ownership does not authorize serving rejected asset or background routes`() {
        val assetUrl = "https://user@nekori.reader:8443/assets/reader.js"
        assertTrue(NovelWebViewHosts.isAppOwned(assetUrl))
        assertFalse(NovelWebViewAssetLoader.isReaderAssetUrl(assetUrl))

        val backgroundUrl = "https://user@nekori.background:8443/image?id=selected.png"
        assertTrue(NovelWebViewHosts.isAppOwned(backgroundUrl))
        assertNull(NovelWebViewBackground.imageId(backgroundUrl))

        val chapterAssetUrl = "https://user@img.nekori.reader:8443/c1/cover.png"
        assertTrue(NovelWebViewHosts.isAppOwned(chapterAssetUrl))
        assertNull(NovelWebViewImageCache.parseAssetUrl(chapterAssetUrl))
    }
}
