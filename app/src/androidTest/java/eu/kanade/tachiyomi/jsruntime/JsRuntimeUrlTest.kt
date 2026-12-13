package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Exercises the packaged Metro bundle on Hermes, rather than Node's native URL. */
@RunWith(AndroidJUnit4::class)
class JsRuntimeUrlTest {
    private fun runtime(): JsRuntime {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        return JsRuntime(context, network.jsPluginClient, network::defaultUserAgentProvider)
    }

    @Test
    fun packagedRuntimeStartsAndLegacyPluginsCanMutateUrls(): Unit = runBlocking {
        val runtime = runtime()
        val id = "url-startup.test"
        val code = """
            exports.default = {
              id: '$id', name: 'URL startup test', version: '1', site: 'https://source.invalid',
              parseChapter() {
                const url = new URL('/novels/old/?p=1#read', this.site);
                const params = url.searchParams;
                url.pathname = '/novels/next/';
                params.set('p', '2');
                const cover = new URL('http://old.invalid/book.jpg');
                cover.protocol = 'https:';
                cover.hostname = 'www.old.invalid';
                return JSON.stringify({
                  href: url.href, cover: cover.href,
                  sameParams: params === url.searchParams,
                  paramsType: params instanceof URLSearchParams,
                  relative: new URL('../last', url).pathname,
                });
              },
            };
        """.trimIndent()
        runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}""")
        assertEquals(JsRuntimeState.JS_READY, runtime.state)
        val chapter = Json.parseToJsonElement(
            runtime.call("plugin.chapter", """{"id":"$id","path":"/chapter","work":"/work"}"""),
        ).jsonObject
        val result = Json.parseToJsonElement(chapter.getValue("html").jsonPrimitive.content).jsonObject
        assertEquals("https://source.invalid/novels/next/?p=2#read", result.getValue("href").jsonPrimitive.content)
        assertEquals("https://www.old.invalid/book.jpg", result.getValue("cover").jsonPrimitive.content)
        assertEquals("true", result.getValue("sameParams").jsonPrimitive.content)
        assertEquals("true", result.getValue("paramsType").jsonPrimitive.content)
        assertEquals("/novels/last", result.getValue("relative").jsonPrimitive.content)
        runtime.call("plugin.unload", """{"id":"$id"}""")
    }

    @Test
    fun unconfiguredLegacyServerCanLoadAndOpenItsSettings(): Unit = runBlocking {
        val runtime = runtime()
        val id = "unconfigured-${System.nanoTime()}.test"
        val code = """
            const { storage } = require('@libs/storage');
            exports.default = {
              id: '$id', name: 'Self hosted', version: '1', site: storage.get('url'),
              pluginSettings: { url: { label: 'Server URL', value: '' } },
              popularNovels() { return []; },
            };
        """.trimIndent()
        val metadata = Json.parseToJsonElement(
            runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}"""),
        ).jsonObject
        assertEquals("", metadata.getValue("baseUrl").jsonPrimitive.content)
        val settings = Json.parseToJsonElement(runtime.call("plugin.settings", """{"id":"$id"}""")).jsonObject
        assertEquals("", settings.getValue("values").jsonObject.getValue("url").jsonPrimitive.content)
        runtime.call("plugin.unload", """{"id":"$id"}""")
    }
}
