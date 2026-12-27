package eu.kanade.tachiyomi.jsruntime

import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import org.junit.Assume.assumeTrue

internal fun cacheTestPage(path: String) = Page(0, path).apply { workPath = "/book" }

internal suspend fun withCacheTestSource(
    id: String,
    script: String,
    test: suspend CoroutineScope.(JsSource, JsRuntime) -> Unit,
) = coroutineScope {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assumeTrue(context.packageName == "app.yuneko.nekori.dev.upstreamqa")
    val graph = context.appGraph
    val runtime = graph.jsRuntime
    val source = JsSource(
        installedPlugin = InstalledJsPlugin(
            plugin = JsPlugin(id, "Cache fixture", "https://fixture.invalid", version = "1"),
            code = script,
            installedVersion = "1",
            repositoryUrl = "",
        ),
        hermesRuntime = runtime,
        applicationScope = this,
        domainForwarding = graph.networkHelper.domainForwarding,
    )
    try {
        withTimeout(30_000) { test(source, runtime) }
    } finally {
        runtime.call("plugin.unload", """{"id":"$id","key":"$id"}""")
    }
}
