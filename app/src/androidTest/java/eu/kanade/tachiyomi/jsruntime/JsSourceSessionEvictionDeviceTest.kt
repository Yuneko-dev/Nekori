package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JsSourceSessionEvictionDeviceTest {

    @Test
    fun nativeCacheIsEvictedEvenIfTheHermesGenerationHasAlreadyUnloaded() = runBlocking {
        val id = "cache.retirement.fixture"
        val script = """
            exports.default = {
              id: '$id', name: 'Cache fixture', version: '1', site: 'https://fixture.invalid',
              parseNovel: async path => ({ name: path, path, chapters: [] }),
              parseChapter: async path => '<p>' + path + '</p>',
            };
        """.trimIndent()
        withCacheTestSource(id, script) { source, runtime ->
            // Observe the real cache without introducing a production diagnostics API.
            val shared = JsSource::class.java.getDeclaredField("shared").apply { isAccessible = true }.get(source)
            val content = shared.javaClass.getDeclaredField("content").apply { isAccessible = true }
                .get(shared) as Map<*, *>
            val kept = source.beginSession()
            val closed = source.beginSession()
            source.forSession(kept).fetchChapterContent(cacheTestPage("/kept"))
            source.forSession(closed).fetchChapterContent(cacheTestPage("/closed"))
            assertEquals(2, content.size)
            source.endSession(closed)
            assertEquals(1, content.size)
            runtime.call("plugin.unload", """{"id":"$id","key":"$id"}""")
            val rejected = runCatching { source.endSession(kept) }.exceptionOrNull()
            assertTrue(rejected?.message.orEmpty().contains("not loaded", ignoreCase = true))
            assertEquals(0, content.size)
            val stale = runCatching { source.forSession(kept).fetchChapterContent(cacheTestPage("/kept")) }
            assertEquals("Plugin workflow closed", stale.exceptionOrNull()?.message)
        }
    }
}
