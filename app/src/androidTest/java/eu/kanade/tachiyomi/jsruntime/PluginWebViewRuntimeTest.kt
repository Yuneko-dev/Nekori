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

/** Device acceptance for the packaged Hermes -> Kotlin -> WebView round trip. */
@RunWith(AndroidJUnit4::class)
class PluginWebViewRuntimeTest {
    @Test
    fun packagedPluginCanInjectAwaitWaitAndRunWasm(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        val runtime = JsRuntime(context, network.jsPluginClient, network::defaultUserAgentProvider)
        val id = "webview-runtime.test"
        val code = """
            const {webview}=require('@nekori/webview');
            exports.default={id:'$id',name:'WebView test',version:'1',site:'https://source.invalid',minApiVersion:2,
              async parseChapter(){
                const result=await webview.run({timeout:10000},async page=>{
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
            val content = Json.parseToJsonElement(
                runtime.call("plugin.chapter", """{"id":"$id","path":"/chapter","work":"/book"}"""),
            ).jsonObject
            val result = Json.parseToJsonElement(content.getValue("html").jsonPrimitive.content).jsonObject
            assertEquals("1,2", result.getValue("early").jsonPrimitive.content)
            assertEquals("42", result.getValue("wasm").jsonPrimitive.content)
            assertEquals("passed", result.getValue("argument").jsonPrimitive.content)
        } finally {
            runtime.call("plugin.unload", """{"id":"$id"}""")
        }
    }
}
