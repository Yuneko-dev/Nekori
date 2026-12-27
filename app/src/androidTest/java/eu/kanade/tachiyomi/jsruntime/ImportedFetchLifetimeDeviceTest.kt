package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ImportedFetchLifetimeDeviceTest {
    @Test
    fun completedImportedRequestsReleaseCallerListeners() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.yuneko.nekori.dev.upstreamqa")
        val runtime = context.appGraph.jsRuntime
        val id = "qa-imported-fetch-lifetime"
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                try {
                    repeat(17) {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val reader = socket.getInputStream().bufferedReader()
                            while (!reader.readLine().isNullOrEmpty()) { /* request headers */ }
                            socket.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(),
                            )
                        }
                    }
                } catch (e: SocketException) {
                    if (!server.isClosed) throw e
                }
            }
            val site = "http://127.0.0.1:${server.localPort}"
            val measurement = """
                const parent=new AbortController(), signal=parent.signal, listeners=new Set();
                const add=signal.addEventListener.bind(signal), remove=signal.removeEventListener.bind(signal);
                Object.defineProperty(signal,'addEventListener',{value:function(t,f,o){
                  const v=add(t,f,o);if(t==='abort')listeners.add(f);return v;
                }});
                Object.defineProperty(signal,'removeEventListener',{value:function(t,f,o){
                  const v=remove(t,f,o);if(t==='abort')listeners.delete(f);return v;
                }});
                let received=0, reads=0;
                const count=()=>received++;
                signal.addEventListener('abort',count);
                const positive=listeners.size;
                signal.removeEventListener('abort',count);
                const baseline=listeners.size;
                async function measure(fetcher,path){
                  const op=path.split('/').pop();
                  if(op==='metrics')return [positive,baseline,listeners.size,reads].join('|');
                  const res=await fetcher('$site/p',{signal});
                  if(op==='clone'){
                    const clone=res.clone();
                    signal.addEventListener('abort',count);parent.abort();
                    return [received,await res.text(),await clone.text()].join('|');
                  }
                  if(op!=='read')throw Error('Unknown operation: '+path);
                  const text=await res.text();
                  if(text!=='ok')throw Error('Wrong body');
                  reads++;
                  return text;
                }
            """.trimIndent()
            val v3Id = "$id-v3"
            val v3 = """
                const {definePlugin,NekoriEvents}=require('@nekori/api/plugin');
                $measurement
                exports.default=definePlugin({
                  apiVersion:3,id:'$v3Id',name:'QA V3 fetch',version:'1.0.0',lang:'English',
                  baseUrl:'$site',
                  renderHomepage(){return [{type:'popular'}]},
                  details(){return {path:'w',title:'Work',layout:'flat',chapters:[]}},
                  async chapter({ctx,path}){return {state:'ready',html:await measure(ctx.fetch,path)}}
                },e=>{e.handle(NekoriEvents.HomepageAction,()=>({items:[],hasNextPage:false}));});
            """.trimIndent()
            val legacyId = "$id-legacy"
            val legacy = """
                const {fetchApi}=require('@libs/fetch');
                $measurement
                module.exports.default={
                  id:'$legacyId',name:'QA legacy fetch',version:'1',site:'$site',
                  async parseChapter(path){return measure(fetchApi,path)}
                };
            """.trimIndent()
            suspend fun chapter(pluginId: String, path: String): String {
                val raw = runtime.call("plugin.chapter", """{"id":"$pluginId","path":"/$path","work":"/w"}""")
                return Json.parseToJsonElement(raw).jsonObject.getValue("html").jsonPrimitive.content
            }
            try {
                for ((pluginId, code) in listOf(v3Id to v3, legacyId to legacy)) {
                    runtime.call("plugin.load", """{"id":"$pluginId","code":${JsonPrimitive(code)}}""")
                    try {
                        repeat(8) { assertEquals("ok", chapter(pluginId, "read")) }
                        assertEquals(pluginId, "1|0|0|8", chapter(pluginId, "metrics"))
                        if (pluginId == legacyId) {
                            assertEquals("1|ok|ok", chapter(pluginId, "clone"))
                        }
                    } finally {
                        runtime.call("plugin.unload", """{"id":"$pluginId"}""")
                    }
                }
            } finally {
                server.close()
                worker.join(1_000)
            }
        }
    }
}
