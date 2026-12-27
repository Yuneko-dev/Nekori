package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/** Device acceptance for the packaged Hermes -> Kotlin -> WebView round trip. */
@RunWith(AndroidJUnit4::class)
class PluginWebViewRuntimeTest {
    private val runtime by lazy { InstrumentationRegistry.getInstrumentation().targetContext.appGraph.jsRuntime }

    @Test
    fun packagedPluginCanInjectAwaitWaitAndRunWasm(): Unit = runBlocking {
        val id = "webview-runtime.test"
        // Older prebuilt plugins still pass allowedOrigin. It must not block loadHtml's internal data URL.
        val code = """
            const {webview}=require('@nekori/webview');
            exports.default={id:'$id',name:'WebView test',version:'1',site:'https://source.invalid',minApiVersion:2,
              isNekoriPlugin:true,
              async parseChapter(){
                const result=await webview.run({timeout:10000,allowedOrigin:this.site},async page=>{
                  await page.addInitScript('window.early=[1];');
                  await page.addInitScript('window.early.push(2);');
                  await page.loadHtml('<script>window.sawEarly=window.early.join(",");</script><p id="content"></p><script>setTimeout(()=>document.querySelector("#content").textContent="ready",50)</script>',{baseURL:this.site+'/fixture'});
                  await page.waitFor('return document.querySelector("#content").textContent === "ready";');
                  return page.evaluate(`
                    await new Promise(resolve=>setTimeout(resolve,20));
                    const {instance}=await WebAssembly.instantiate(new Uint8Array([0,97,115,109,1,0,0,0,1,7,1,96,2,127,127,1,127,3,2,1,0,7,7,1,3,97,100,100,0,0,10,9,1,7,0,32,0,32,1,106,11]));
                    return {early:window.sawEarly,wasm:instance.exports.add(20,22),argument:args.value};
                  `,{value:'passed'});
                });
                return {state:'ready',type:'novel',html:JSON.stringify(result)};
              }
            };
        """.trimIndent()
        runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}""")
        try {
            val result = chapter(id, "/chapter")
            assertEquals("1,2", result.getValue("early").jsonPrimitive.content)
            assertEquals("42", result.getValue("wasm").jsonPrimitive.content)
            assertEquals("passed", result.getValue("argument").jsonPrimitive.content)
        } finally {
            runtime.call("plugin.unload", """{"id":"$id"}""")
        }
    }

    @Test
    fun hiddenFetchReadsSameOriginDomAndRejectsHttpErrorsAndForeignRedirects(): Unit = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val site = "http://127.0.0.1:${server.localPort}"
            val id = "hidden-fetch.test"
            val code = """
                const {fetchViaWebview}=require('@libs/fetch');
                exports.default={id:'$id',name:'Hidden fetch test',version:'1',site:'$site',
                  async parseChapter(path){
                    const options = {timeoutMs:10000,settleMs:0};
                    if (path === '/selector') options.waitForSelector = '.content';
                    return JSON.stringify(await fetchViaWebview(this.site + path,options));
                  }
                };
            """.trimIndent()
            launch(Dispatchers.IO) {
                try {
                    while (!server.isClosed) server.accept().use { it.servePage(server.localPort) }
                } catch (error: SocketException) {
                    if (!server.isClosed) throw error
                }
            }
            runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}""")
            try {
                val success = chapter(id, "/ok")
                assertEquals(JsonPrimitive(true), success["ok"])
                assertEquals(JsonPrimitive("$site/ok"), success["url"])
                assertEquals(JsonPrimitive("Loopback"), success["title"])
                val selected = chapter(id, "/selector")
                assertEquals(JsonPrimitive(true), selected["ok"])
                assertTrue(selected.getValue("html").jsonPrimitive.content.contains(">ready</p>"))
                assertRejected(id, "/error", "HTTP 500")
                assertRejected(id, "/redirect", "WEBVIEW_NAVIGATION_BLOCKED")
            } finally {
                runtime.call("plugin.unload", """{"id":"$id"}""")
            }
        }
    }

    private suspend fun chapter(id: String, path: String): JsonObject {
        val content = Json.parseToJsonElement(
            runtime.call("plugin.chapter", """{"id":"$id","path":"$path","work":"/book"}"""),
        ).jsonObject
        return Json.parseToJsonElement(content.getValue("html").jsonPrimitive.content).jsonObject
    }

    private suspend fun assertRejected(id: String, path: String, expected: String) {
        val error = runCatching { chapter(id, path) }.exceptionOrNull()
        assertTrue(
            "Expected $expected for $path, got $error",
            error is JsRuntimeException && expected in error.message.orEmpty(),
        )
    }

    private fun Socket.servePage(port: Int) {
        soTimeout = 5000
        val request = getInputStream().bufferedReader()
        val path = request.readLine()?.substringAfter(' ')?.substringBefore(' ') ?: return
        while (!request.readLine().isNullOrEmpty()) {
            // Drain the request headers before responding.
        }
        val status = when (path) {
            "/selector", "/error" -> "500 Internal Server Error"
            "/redirect" -> "302 Found\r\nLocation: http://localhost:$port/ok"
            else -> "200 OK"
        }
        val body = """
            <!doctype html><title>Loopback</title>
            <p class="content"> </p><p class="content" id="target"></p>
            <script>setTimeout(()=>document.getElementById('target').textContent='ready',100)</script>
        """.trimIndent()
        getOutputStream().bufferedWriter().use { output ->
            output.write("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n")
            output.write("Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body")
        }
    }
}
