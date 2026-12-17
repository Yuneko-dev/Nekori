package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class NovelWebViewImageCacheTest {

    private val caches = mutableListOf<NovelWebViewImageCache>()
    private val cacheScopes = mutableListOf<CoroutineScope>()

    private fun makeCache(
        tempDir: File,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    ) = testNovelWebViewImageCache(tempDir, scope).also {
        caches += it
        cacheScopes += scope
    }

    @AfterEach
    fun cleanUp() = runBlocking {
        cacheScopes.forEach { it.cancel() }
        withTimeout(10_000) {
            cacheScopes.flatMap { it.coroutineContext[Job]?.children?.toList().orEmpty() }.joinAll()
        }
        caches.forEach { it.clear() }
    }

    private fun fakeLoader(vararg files: Pair<String, ByteArray>): PageLoader {
        val fileMap = mapOf(*files)
        return object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = emptyList()
            override suspend fun getPageDataStream(url: String): java.io.InputStream? =
                fileMap[url]?.let { ByteArrayInputStream(it.copyOf()) }
        }
    }

    @Test
    fun `intercept supplies media types for embedded chapter assets`(@TempDir tempDir: Path) {
        val cache = makeCache(tempDir.toFile())
        val assets = mapOf(
            "cover.JPEG" to "image/jpeg",
            "art.svg?version=1.png" to "image/svg+xml",
            "page.webp" to "image/webp",
            "page.avif" to "image/avif",
            "page.bmp" to "image/bmp",
            "icon.ico" to "image/x-icon",
            "theme.css" to "text/css",
            "script.js" to "text/javascript",
            "module.mjs" to "text/javascript",
            "face.woff" to "font/woff",
            "face.woff2" to "font/woff2",
            "face.ttf" to "font/ttf",
            "face.otf" to "font/otf",
            "clip.mp4" to "video/mp4",
            "clip.webm" to "video/webm",
            "clip.ogg" to "video/ogg",
            "clip.ogv" to "video/ogg",
            "voice.mp3" to "audio/mpeg",
            "voice.wav" to "audio/wav",
            "voice.m4a" to "audio/mp4",
            "captions.vtt" to "text/vtt",
            "cover" to "image/jpeg",
        )
        for ((path, expected) in assets) {
            val loader = fakeLoader(path to byteArrayOf(1))
            val response = cache.interceptAndClose("tsundoku-novel-image://$path", 1L, loader)
            assertEquals(expected, response?.mimeType, path)
        }
    }

    @Test
    fun `intercept returns null for https URL`(@TempDir tempDir: Path) {
        val cache = makeCache(tempDir.toFile())
        assertNull(cache.interceptAndClose("https://example.com/image.jpg", null, null))
    }

    @Test
    fun `intercept returns null for data URI`(@TempDir tempDir: Path) {
        val cache = makeCache(tempDir.toFile())
        assertNull(cache.interceptAndClose("data:image/png;base64,abc", null, null))
    }

    @Test
    fun `intercept loads JPEG synchronously when not in cache`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val loader = fakeLoader("cover.jpg" to imageBytes)
        val cache = makeCache(tempDir.toFile())

        val response = cache.interceptAndClose(
            url = "tsundoku-novel-image://cover.jpg",
            fallbackChapterId = 1L,
            fallbackLoader = loader,
        )

        assertNotNull(response)
        val cachedFiles = tempDir.toFile().listFiles { f -> f.extension == "jpg" }
        assertNotNull(cachedFiles)
        assertArrayEquals(imageBytes, cachedFiles!!.first().readBytes())
    }

    @Test
    fun `intercept loads PNG synchronously when not in cache`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte())
        val loader = fakeLoader("figure.png" to imageBytes)
        val cache = makeCache(tempDir.toFile())

        val response = cache.interceptAndClose(
            url = "tsundoku-novel-image://figure.png",
            fallbackChapterId = 2L,
            fallbackLoader = loader,
        )

        assertNotNull(response)
        val cachedFiles = tempDir.toFile().listFiles { f -> f.extension == "png" }
        assertNotNull(cachedFiles)
        assertArrayEquals(imageBytes, cachedFiles!!.first().readBytes())
    }

    @Test
    fun `intercept serves from cache on second request without calling loader again`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0x47.toByte(), 0x49.toByte(), 0x46.toByte())
        var loadCount = 0
        val loader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = emptyList()
            override suspend fun getPageDataStream(url: String): java.io.InputStream? {
                loadCount++
                return ByteArrayInputStream(imageBytes.copyOf())
            }
        }
        val cache = makeCache(tempDir.toFile())

        cache.interceptAndClose("tsundoku-novel-image://anim.gif", 1L, loader)
        cache.interceptAndClose("tsundoku-novel-image://anim.gif", 1L, loader)

        assert(loadCount == 1) { "Loader should only be called once; second hit should come from cache" }
    }

    @Test
    fun `intercept returns null when no loader is available`(@TempDir tempDir: Path) {
        val cache = makeCache(tempDir.toFile())
        assertNull(cache.interceptAndClose("tsundoku-novel-image://cover.jpg", null, null))
    }

    @Test
    fun `intercept returns null when loader has no image for path`(@TempDir tempDir: Path) {
        val loader = fakeLoader()
        val cache = makeCache(tempDir.toFile())
        assertNull(cache.interceptAndClose("tsundoku-novel-image://missing.jpg", 1L, loader))
    }

    @Test
    fun `intercept resolves chapterId-prefixed URL and uses matching chapter loader`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val loader = fakeLoader("img.jpg" to imageBytes)
        val cache = makeCache(tempDir.toFile())
        cache.schedulePrefetch(content = "", chapterId = 42L, loader = loader)

        val response = cache.interceptAndClose(
            url = "tsundoku-novel-image://42/img.jpg",
            fallbackChapterId = null,
            fallbackLoader = loader,
        )

        assertNotNull(response)
        val cachedFiles = tempDir.toFile().listFiles { f -> f.extension == "jpg" }
        assertNotNull(cachedFiles)
        assertArrayEquals(imageBytes, cachedFiles!!.first().readBytes())
    }

    @Test
    fun `different chapters with same filename load independently`(@TempDir tempDir: Path) {
        val ch3Bytes = byteArrayOf(0x01.toByte())
        val ch4Bytes = byteArrayOf(0x02.toByte())
        val loader3 = fakeLoader("image_0.jpg" to ch3Bytes)
        val loader4 = fakeLoader("image_0.jpg" to ch4Bytes)
        val cache = makeCache(tempDir.toFile())
        cache.schedulePrefetch(content = "", chapterId = 3L, loader = loader3)
        cache.schedulePrefetch(content = "", chapterId = 4L, loader = loader4)

        val r3 = cache.interceptAndClose("tsundoku-novel-image://3/image_0.jpg", null, loader3)
        val r4 = cache.interceptAndClose("tsundoku-novel-image://4/image_0.jpg", null, loader4)

        assertNotNull(r3)
        assertNotNull(r4)
        val cachedFiles = tempDir.toFile().listFiles { f -> f.extension == "jpg" }
        assertNotNull(cachedFiles)
        assert(cachedFiles!!.size == 2) { "Expected 2 distinct cache files, got ${cachedFiles.size}" }
        val allBytes = cachedFiles.map { it.readBytes() }.sortedWith(compareBy { it[0] })
        assertArrayEquals(ch3Bytes, allBytes[0])
        assertArrayEquals(ch4Bytes, allBytes[1])
    }

    @Test
    fun `unprefixed relative folder matching a registered chapter id is not treated as a prefix`(
        @TempDir tempDir: Path,
    ) {
        val folderBytes = byteArrayOf(0x11.toByte())
        val baseLoader = fakeLoader("3/cover.jpg" to folderBytes)
        val otherLoader = fakeLoader("cover.jpg" to byteArrayOf(0x22.toByte()))
        val cache = makeCache(tempDir.toFile())
        cache.schedulePrefetch(content = "", chapterId = 3L, loader = otherLoader)

        // Real asset slashes are %2F-encoded, so the unprefixed ref carries no literal slash and the
        // leading "3" must resolve as a relative folder, not the registered chapter id 3.
        val response = cache.interceptAndClose(
            url = "tsundoku-novel-image://3%2Fcover.jpg",
            fallbackChapterId = 7L,
            fallbackLoader = baseLoader,
        )

        assertNotNull(response)
        val cachedFiles = tempDir.toFile().listFiles { f -> f.extension == "jpg" }
        assertNotNull(cachedFiles)
        assertArrayEquals(folderBytes, cachedFiles!!.first().readBytes())
    }

    @Test
    fun `schedulePrefetch populates cache so intercept is a hit`(@TempDir tempDir: Path) = runBlocking {
        val imageBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val loader = fakeLoader("hero.jpg" to imageBytes)
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + Dispatchers.IO)
        val cache = makeCache(tempDir.toFile(), scope)

        cache.schedulePrefetch(
            content = """<img src="tsundoku-novel-image://hero.jpg"/>""",
            chapterId = 5L,
            loader = loader,
        )

        withTimeout(10_000) {
            owner.children.toList().joinAll()
        }

        var loadCount = 0
        val countingLoader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = emptyList()
            override suspend fun getPageDataStream(url: String): java.io.InputStream? {
                loadCount++
                return null
            }
        }

        val response = cache.interceptAndClose(
            url = "tsundoku-novel-image://5/hero.jpg",
            fallbackChapterId = 5L,
            fallbackLoader = countingLoader,
        )

        assertNotNull(response, "Prefetched image must be served from cache")
        assert(loadCount == 0) { "Counting loader must not be called when cache is warm" }
    }

    @Test
    fun `intercept blocks parent path traversal`(@TempDir tempDir: Path) {
        val cache = makeCache(tempDir.toFile())
        val loader = fakeLoader("../../secret.png" to byteArrayOf(1), "dir\\..\\secret.png" to byteArrayOf(1))
        val scheme = NovelWebViewImageCache.URL_SCHEME_NOVEL_IMAGE
        assertNull(cache.interceptAndClose("$scheme..%2F..%2Fsecret.png", 1L, loader))
        assertNull(cache.interceptAndClose("${scheme}dir%5C..%5Csecret.png", 1L, loader))
    }

    @Test
    fun `schedulePrefetch ignores parent path traversal`(@TempDir tempDir: Path) = runBlocking {
        val loaded = AtomicInteger(0)
        val loader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = emptyList()
            override suspend fun getPageDataStream(url: String): java.io.InputStream? {
                loaded.incrementAndGet()
                return ByteArrayInputStream(byteArrayOf(1))
            }
        }
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + Dispatchers.IO)
        val cache = makeCache(tempDir.toFile(), scope)

        cache.schedulePrefetch(
            content = """<img src="${NovelWebViewImageCache.URL_SCHEME_NOVEL_IMAGE}..%2F..%2Fsecret.png">""",
            chapterId = 1L,
            loader = loader,
        )
        withTimeout(10_000) {
            owner.children.toList().joinAll()
        }
        assertEquals(0, loaded.get())
    }

    @Test
    fun `schedulePrefetch stops url matching at css parens, entities, and srcset commas`(@TempDir tempDir: Path) =
        runBlocking {
            val requested = CopyOnWriteArrayList<String>()
            val loader = object : PageLoader() {
                override var isLocal = true
                override suspend fun getPages(): List<ReaderPage> = emptyList()
                override suspend fun getPageDataStream(url: String): java.io.InputStream? {
                    requested += url
                    return ByteArrayInputStream(byteArrayOf(1))
                }
            }
            val owner = SupervisorJob()
            val scope = CoroutineScope(owner + Dispatchers.IO)
            val cache = makeCache(tempDir.toFile(), scope)
            val scheme = NovelWebViewImageCache.URL_SCHEME_NOVEL_IMAGE
            cache.schedulePrefetch(
                content = """<div style="background:url($scheme${"bg.png"})"></div>""" +
                    """<div style="background:url(&quot;${scheme}q.png&quot;)"></div>""" +
                    """<img srcset="${scheme}a.jpg, ${scheme}b.jpg 2x">""",
                chapterId = 9L,
                loader = loader,
            )
            withTimeout(10_000) {
                owner.children.toList().joinAll()
            }
            assertEquals(setOf("bg.png", "q.png", "a.jpg", "b.jpg"), requested.toSet())
        }

    @Test
    fun `intercept serves img nekori reader assets with CORS and no-store headers`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte())
        val loader = fakeLoader("OEBPS/Images/cover.png" to imageBytes)
        val cache = makeCache(tempDir.toFile())
        cache.schedulePrefetch(content = "", chapterId = 12L, loader = loader)

        val response = cache.interceptAndClose(
            url = "https://img.nekori.reader/c12/OEBPS/Images/cover.png",
            fallbackChapterId = null,
            fallbackLoader = null,
        )

        assertNotNull(response)
        assertEquals("image/png", response!!.mimeType)
        assertNull(response.encoding)
        assertEquals(200, response.statusCode)
        assertEquals("OK", response.reasonPhrase)
        assertEquals("*", response.responseHeaders["Access-Control-Allow-Origin"])
        assertEquals("no-store", response.responseHeaders["Cache-Control"])
    }

    @Test
    fun `intercept falls back to fallbackChapterId for untagged x asset url`(@TempDir tempDir: Path) {
        val imageBytes = byteArrayOf(0x01, 0x02, 0x03)
        val loader = fakeLoader("fonts/book.woff2" to imageBytes)
        val cache = makeCache(tempDir.toFile())

        val response = cache.interceptAndClose(
            url = "https://img.nekori.reader/x/fonts/book.woff2",
            fallbackChapterId = 5L,
            fallbackLoader = loader,
        )

        assertNotNull(response)
        assertEquals("font/woff2", response!!.mimeType)
        assertNull(response.encoding)
        assertEquals("*", response.responseHeaders["Access-Control-Allow-Origin"])
    }

    @Test
    fun `intercept ignores nekori reader origin and blocks traversal on img nekori reader`(@TempDir tempDir: Path) {
        val loader = fakeLoader(
            "assets/reader.js" to byteArrayOf(1),
            "fonts/custom" to byteArrayOf(1),
            "../../secret.png" to byteArrayOf(1),
            "dir\\..\\secret.png" to byteArrayOf(1),
        )
        val cache = makeCache(tempDir.toFile())

        assertNull(cache.interceptAndClose("https://nekori.reader/assets/reader.js", 1L, loader))
        assertNull(cache.interceptAndClose("https://nekori.reader/fonts/custom", 1L, loader))
        assertNull(cache.interceptAndClose("https://nekori.reader/c1/assets/reader.js", 1L, loader))
        assertNull(cache.interceptAndClose("https://img.nekori.reader/c1/..%2F..%2Fsecret.png", 1L, loader))
        assertNull(cache.interceptAndClose("https://img.nekori.reader/c1/dir%5C..%5Csecret.png", 1L, loader))
    }

    @Test
    fun `schedulePrefetch handles img nekori reader urls and skips traversal`(@TempDir tempDir: Path) = runBlocking {
        val requested = CopyOnWriteArrayList<String>()
        val loader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = emptyList()
            override suspend fun getPageDataStream(url: String): java.io.InputStream? {
                requested += url
                return ByteArrayInputStream(byteArrayOf(1))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cache = makeCache(tempDir.toFile(), scope)

        cache.schedulePrefetch(
            content = """<img src="https://img.nekori.reader/c9/a.png">""" +
                """<img src="https://img.nekori.reader/c9/..%2Fsecret.png">""" +
                """<img src="https://img.nekori.reader/c10/other.png">""",
            chapterId = 9L,
            loader = loader,
        )
        withTimeout(5_000) {
            scope.coroutineContext[Job]!!.children.toList().joinAll()
        }
        assertEquals(listOf("a.png"), requested.toList())
    }
}

private fun NovelWebViewImageCache.interceptAndClose(
    url: String,
    fallbackChapterId: Long?,
    fallbackLoader: PageLoader?,
) = intercept(url, fallbackChapterId, fallbackLoader).also { it?.data?.close() }
