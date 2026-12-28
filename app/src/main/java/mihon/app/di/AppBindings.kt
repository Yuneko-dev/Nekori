package mihon.app.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.discord.DiscordAuth
import eu.kanade.tachiyomi.discord.DiscordPreferences
import eu.kanade.tachiyomi.discord.DiscordRpcManager
import eu.kanade.tachiyomi.discord.DiscordSecureStore
import eu.kanade.tachiyomi.discord.SensitiveContentPolicy
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.core.metro.IsDebugBuild
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.util.system.logcat
import tsundoku.telemetry.TelemetryConfig

@BindingContainer
object AppBindings {

    @Provides
    @SingleIn(AppScope::class)
    @AppCoroutineScope
    fun providesAppCoroutineScope(@IsDebugBuild isDebugBuild: Boolean): CoroutineScope {
        // Work here outlives the screen that started it, so a failure would crash the app on whatever screen is open
        // by then. Debug builds still crash so the bug gets noticed.
        val handler = CoroutineExceptionHandler { _, throwable ->
            if (isDebugBuild) {
                val thread = Thread.currentThread()
                thread.uncaughtExceptionHandler?.uncaughtException(thread, throwable)
            } else {
                logcat(LogPriority.ERROR, throwable) { "Uncaught exception in the app scope" }
                TelemetryConfig.recordException(throwable)
            }
        }
        return CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesXML(): XML = XML.v1 {
        policy {
            ignoreUnknownChildren()
            autoPolymorphic = true
        }
        xmlDeclMode = XmlDeclMode.Charset
        xmlVersion = XmlVersion.XML10
        setIndent(2)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesProtoBuf(): ProtoBuf = ProtoBuf

    @Provides
    @SingleIn(AppScope::class)
    fun providesJsRuntime(
        context: Context,
        networkHelper: NetworkHelper,
        networkPreferences: NetworkPreferences,
    ): JsRuntime = JsRuntime(
        context = context,
        networkClient = networkHelper.jsPluginClient,
        userAgentProvider = networkHelper::defaultUserAgentProvider,
        webViewLimit = networkPreferences.pluginWebViewLimit::get,
    )

    @Provides
    @SingleIn(AppScope::class)
    internal fun providesDiscordSecureStore(context: Context): DiscordSecureStore =
        DiscordSecureStore(context)

    @Provides
    @SingleIn(AppScope::class)
    internal fun providesDiscordAuth(
        context: Context,
        networkHelper: NetworkHelper,
        json: Json,
        @AppCoroutineScope scope: CoroutineScope,
        store: DiscordSecureStore,
    ): DiscordAuth = DiscordAuth(
        context = context,
        client = networkHelper.client,
        json = json,
        scope = scope,
        store = store,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesDiscordRpcManager(
        context: Context,
        networkHelper: NetworkHelper,
        json: Json,
        @AppCoroutineScope scope: CoroutineScope,
        auth: DiscordAuth,
        preferences: DiscordPreferences,
        basePreferences: BasePreferences,
        sensitiveContentPolicy: SensitiveContentPolicy,
    ): DiscordRpcManager = DiscordRpcManager(
        context = context,
        client = networkHelper.client,
        json = json,
        scope = scope,
        auth = auth,
        preferences = preferences,
        basePreferences = basePreferences,
        sensitiveContentPolicy = sensitiveContentPolicy,
    )
}
