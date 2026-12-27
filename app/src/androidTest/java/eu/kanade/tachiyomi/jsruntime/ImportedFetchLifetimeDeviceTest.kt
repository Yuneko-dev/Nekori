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
            val code = """
                const {definePlugin,NekoriEvents}=require('@nekori/api/plugin');
                const {fetchApi}=require('@libs/fetch');
                const parent=new AbortController(), signal=parent.signal, listeners=new Set();
                const add=signal.addEventListener.bind(signal), remove=signal.removeEventListener.bind(signal);
                Object.defineProperty(signal,'addEventListener',{value:function(t,f,o){
                  const v=add(t,f,o);if(t==='abort')listeners.add(f);return v;
                }});
                Object.defineProperty(signal,'removeEventListener',{value:function(t,f,o){
                  const v=remove(t,f,o);if(t==='abort')listeners.delete(f);return v;
                }});
                let received=0;
                const count=()=>received++;
                signal.addEventListener('abort',count);
                const positive=listeners.size;
                signal.removeEventListener('abort',count);
                const baseline=listeners.size;
                let ctxCount=-1,importCount=-1,reads=0,cloneText='';
                exports.default=definePlugin({
                  apiVersion:3,id:'$id',name:'QA fetch',version:'1.0.0',lang:'English',
                  baseUrl:'$site',assets:{icon:'icon.png'},
                  renderHomepage(){return [{type:'popular'}]},
                  details(){return {path:'w',title:'Work',layout:'flat',chapters:[]}},
                  async search({ctx,query}){
                    if(query==='ctx'||query==='import'){
                      const res=await (query==='ctx'?ctx.fetch:fetchApi)('$site/p',{signal});
                      if(await res.text()!=='ok')throw Error('Wrong body'); reads++;
                    }else if(query==='afterCtx'){ctxCount=listeners.size}
                    else if(query==='afterImport'){importCount=listeners.size}
                    else if(query==='clone'){
                      const res=await fetchApi('$site/p',{signal}), clone=res.clone();
                      signal.addEventListener('abort',count);parent.abort();
                      cloneText=(await res.text())+':'+(await clone.text());
                    }
                    return {items:[],hasNextPage:false};
                  },
                  chapter(){return {state:'ready',html:[positive,baseline,ctxCount,importCount,reads,received,cloneText].join('|')}}
                },e=>{e.handle(NekoriEvents.HomepageAction,()=>({items:[],hasNextPage:false}));});
            """.trimIndent()
            try {
                runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}""")
                try {
                    suspend fun search(query: String) {
                        runtime.call("plugin.search", """{"id":"$id","query":"$query","page":1}""")
                    }
                    repeat(8) { search("ctx") }
                    search("afterCtx")
                    repeat(8) { search("import") }
                    search("afterImport")
                    search("clone")
                    val raw = runtime.call("plugin.chapter", """{"id":"$id","path":"c","work":"w"}""")
                    val result = Json.parseToJsonElement(raw).jsonObject.getValue("html").jsonPrimitive.content
                    assertEquals("1|0|0|0|16|1|ok:ok", result)
                } finally {
                    runtime.call("plugin.unload", """{"id":"$id"}""")
                }
            } finally {
                server.close()
                worker.join(1_000)
            }
        }
    }
}
