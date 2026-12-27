package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JsSourceHotCacheDeviceTest {

    @Test
    fun warmChapterReturnsWhileAnotherSessionIsStillInsideHermes() = runBlocking {
        val id = "cache.hit.fixture"
        val script = """
            let resume = null;
            let reads = 0;
            exports.default = {
              id: '$id', name: 'Cache fixture', version: '1', site: 'https://fixture.invalid',
              parseNovel: async path => ({ name: path, path, chapters: [] }),
              parseChapter: async path => {
                if (path === '/slow') await new Promise(resolve => { resume = resolve; });
                return '<p>' + path + ':' + (++reads) + '</p>';
              },
              searchNovels: async query => {
                const state = resume ? 'waiting' : 'idle';
                if (query === 'release' && resume) { resume(); resume = null; }
                return [{ name: state, path: '/gate' }];
              },
            };
        """.trimIndent()
        withCacheTestSource(id, script) { source, runtime ->
            suspend fun gate(query: String): String {
                val result = runtime.call(
                    "plugin.search",
                    """{"id":"$id","key":"$id","query":"$query","page":1}""",
                )
                return Json.parseToJsonElement(result).jsonObject.getValue("items").jsonArray.single()
                    .jsonObject.getValue("title").jsonPrimitive.content
            }

            val first = source.fetchChapterContent(cacheTestPage("/hot")).html
            val token = source.beginSession()
            val slow = async { source.forSession(token).fetchChapterContent(cacheTestPage("/slow")).html }
            try {
                withTimeout(5_000) {
                    while (gate("state") != "waiting") delay(20)
                }
                // Old behavior blocks on slow's mutex until this deadline; no timer releases the JS gate.
                val hot = withTimeout(5_000) { source.fetchChapterContent(cacheTestPage("/hot")).html }
                assertEquals(first, hot)
                assertTrue(hot.contains("/hot:1"))
                assertFalse(slow.isCompleted)
            } finally {
                gate("release")
            }
            assertTrue(slow.await().contains("/slow:2"))
            source.endSession(token)
        }
    }
}
