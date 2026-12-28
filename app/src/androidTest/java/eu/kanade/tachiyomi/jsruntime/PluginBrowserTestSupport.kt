package eu.kanade.tachiyomi.jsruntime

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.ui.reader.ReaderActivityFeedbackTestSupport
import eu.kanade.tachiyomi.ui.webview.DevToolsLiteUi
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.ui.webview.launchBrowser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import java.util.concurrent.atomic.AtomicReference

/** Real authored V3 plugins and the same in-process Compose actions used by DevTools device tests. */
internal object PluginBrowserTestSupport {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    private val runtime get() = context.appGraph.jsRuntime
    val evaluate = ReaderActivityFeedbackTestSupport::evaluate
    val sessions get() = PluginWebViewSessions.sessions.value

    fun launch(): WebViewActivity = launchBrowser("about:blank")

    fun finish(activity: WebViewActivity) = instrumentation.runOnMainSync { activity.finish() }

    suspend fun load(id: String, name: String = id) {
        val code = """
            const {definePlugin,NekoriEvents}=require('@nekori/api/plugin');
            const {webview}=require('@nekori/webview');
            exports.default=definePlugin({
              apiVersion:3,id:'$id',name:'$name',version:'1.0.0',lang:'English',
              baseUrl:'https://browser-fixture.invalid',
              renderHomepage(){return [{type:'popular'}]},
              details(){return {path:'/work',title:'Work',layout:'flat',chapters:[]}},
              async chapter({ctx,path}){return webview.run({signal:ctx.signal,timeout:90000},async page=>{
                await page.loadHtml('<title>Website title</title><input value="keep"><button onclick="window.stage++">Continue</button><script>window.stage=0;window.marker=41;</script>',{baseURL:'https://browser-fixture.invalid/document'});
                if(path!=='/manual')await page.show();
                await page.evaluate('window.presented=true;');
                await page.waitFor('return window.stage>=1;');
                if(path==='/roundtrip'){
                  await page.hide();
                  await page.evaluate('window.marker++;');
                  await page.show();
                  await page.evaluate('window.presentedAgain=true;');
                  await page.waitFor('return window.stage>=2;');
                }
                return {state:'ready',html:await page.evaluate('return document.querySelector("input").value+":"+window.marker;')};
              })}
            },e=>{e.handle(NekoriEvents.HomepageAction,()=>({items:[],hasNextPage:false}));});
        """.trimIndent()
        runtime.call("plugin.load", """{"id":"$id","code":${JsonPrimitive(code)}}""")
    }

    suspend fun unload(id: String) {
        runtime.call("plugin.unload", """{"id":"$id"}""")
        await("$id session removed") { sessions.none { it.pluginId == id } }
    }

    fun CoroutineScope.chapter(id: String, path: String = "/wait"): Deferred<Result<String>> = async(
        Dispatchers.Default,
    ) {
        runCatching {
            runtime.call("plugin.chapter", """{"id":"$id","path":"$path","work":"/work"}""")
        }
    }

    fun pending(id: String): PluginWebViewSession {
        await("$id waits for consent without attaching") {
            sessions.any { it.pluginId == id && it.showRequestToken != null && !it.visible }
        }
        return sessions.single { it.pluginId == id }
    }

    fun visible(id: String): WebView {
        val found = AtomicReference<WebView>()
        await("$id original view attached") {
            val session = sessions.singleOrNull { it.pluginId == id }
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews()
                .flatMap(DevToolsLiteUi::webViews).singleOrNull { it.title == "Website title" }
            if (session?.visible == true && view?.isAttachedToWindow == true) found.set(view)
            found.get() != null
        }
        return found.get()
    }

    fun tabs() {
        val requests = sessions.count { it.showRequestToken != null }
        val label = context.stringResource(TDMR.strings.browser_tabs, 1 + sessions.size)
        DevToolsLiteUi.click(
            if (requests ==
                0
            ) {
                label
            } else {
                "$label. ${context.stringResource(TDMR.strings.browser_request_count, requests)}"
            },
        )
    }

    fun select(name: String) {
        tabs()
        DevToolsLiteUi.click(name)
    }

    fun closeTab(name: String) {
        tabs()
        DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_close_named_tab, name))
        DevToolsLiteUi.click(context.stringResource(MR.strings.action_close))
    }

    fun advance(view: WebView) {
        evaluate(view, "document.querySelector('button').click()")
    }

    suspend fun completed(call: Deferred<Result<String>>, expected: String) {
        val raw = withTimeout(10_000) { call.await() }.getOrThrow()
        assertEquals(expected, Json.parseToJsonElement(raw).jsonObject.getValue("html").jsonPrimitive.content)
    }

    suspend fun rejected(call: Deferred<Result<String>>, expected: String) {
        val error = withTimeout(10_000) { call.await() }.exceptionOrNull()
        assertTrue("Expected $expected, got $error", error is JsRuntimeException && expected == error.pluginErrorCode)
    }

    fun await(label: String, condition: () -> Boolean) = DevToolsLiteUi.await(label, condition)
}
