package eu.kanade.tachiyomi

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProcessGlobalConfig
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.util.DebugLogger
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.createGraphFactory
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.crash.CrashActivity
import eu.kanade.tachiyomi.crash.GlobalExceptionHandler
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.coil.BufferedSourceFetcher
import eu.kanade.tachiyomi.data.coil.ChapterThumbnailImage
import eu.kanade.tachiyomi.data.coil.CoverRequestInterceptor
import eu.kanade.tachiyomi.data.coil.CoverThemeInterceptor
import eu.kanade.tachiyomi.data.coil.MangaCoverFetcher
import eu.kanade.tachiyomi.data.coil.MangaCoverKeyer
import eu.kanade.tachiyomi.data.coil.MangaKeyer
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import eu.kanade.tachiyomi.discord.DiscordRpcManager
import eu.kanade.tachiyomi.network.CrossSiteRedirectInterceptor
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.network.interceptor.rateLimitExempt
import eu.kanade.tachiyomi.ui.base.delegate.SecureActivityDelegate
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import logcat.AndroidLogcatLogger
import logcat.LogPriority
import logcat.LogcatLogger
import mihon.app.di.AppGraph
import mihon.core.metro.AppCoroutineScope
import mihon.core.metro.GraphProvider
import mihon.core.migration.Migration
import mihon.core.migration.Migrator
import org.conscrypt.Conscrypt
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.WidgetManager
import tsundoku.telemetry.TelemetryConfig
import java.security.Security
import kotlin.concurrent.thread
import mihon.icons.materialsymbols.R as MaterialSymbolsR

class App : Application(), DefaultLifecycleObserver, SingletonImageLoader.Factory, GraphProvider<AppGraph> {

    override val graph: AppGraph by lazy {
        createGraphFactory<AppGraph.Factory>().create(context = this, isDebugBuild = isDebugBuildType)
    }

    @Inject private lateinit var preferenceStore: PreferenceStore

    @Inject private lateinit var basePreferences: BasePreferences

    @Inject private lateinit var privacyPreferences: PrivacyPreferences

    @Inject private lateinit var networkPreferences: NetworkPreferences

    @Inject private lateinit var uiPreferences: UiPreferences

    @Inject private lateinit var syncPreferences: SyncPreferences

    // Lazy: only the image loader or async startup uses these, and process starts without UI never build them eagerly
    @Inject private lateinit var coverCache: Lazy<CoverCache>

    @Inject private lateinit var networkHelper: Lazy<NetworkHelper>

    @Inject private lateinit var sourceManager: Lazy<SourceManager>

    @Inject private lateinit var database: Lazy<Database>

    @Inject private lateinit var downloadManager: Lazy<DownloadManager>

    @Inject private lateinit var discordRpcManager: DiscordRpcManager

    @Inject private lateinit var widgetManager: WidgetManager

    @Inject private lateinit var migrations: Set<Migration>

    @Inject @AppCoroutineScope
    private lateinit var appScope: CoroutineScope

    private val disableIncognitoReceiver = DisableIncognitoReceiver()

    @SuppressLint("LaunchActivityFromNotification")
    override fun onCreate() {
        val onCreateStartNs = System.nanoTime()
        appStartNanoTime = onCreateStartNs
        super<Application>.onCreate()
        eu.kanade.tachiyomi.jsruntime.JsRuntime.initializeWebViewHost(this)
        TelemetryConfig.init(applicationContext)

        GlobalExceptionHandler.initialize(applicationContext, CrashActivity::class.java)

        // TLS 1.3 support for Android < 10
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }

        // Avoid potential crashes
        val isMainProcess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val process = getProcessName()
            if (packageName != process) WebView.setDataDirectorySuffix(process)
            packageName == process
        } else {
            true
        }

        if (isMainProcess) useSynchronousWebViewStartup()

        // Warm up the WebView default user agent on the main (UI) thread before any source loads.
        // Some extensions call WebSettings.getDefaultUserAgent() while constructing their sources on
        // a background thread. Off the UI thread that call must wait for the UI thread to run
        // Chromium startup; if the UI thread is simultaneously blocked building the graph, the two
        // deadlock and freeze the splash. Caching the UA here makes the later background calls
        // return instantly without needing the UI thread.
        val webViewUaStartNs = System.nanoTime()
        if (isMainProcess) {
            try {
                WebSettings.getDefaultUserAgent(this)
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to warm up WebView user agent" }
            }
        }
        val webViewUaMs = (System.nanoTime() - webViewUaStartNs) / 1_000_000

        // Code after graph creation reads the default preferences straight away. Loading them takes a disk
        // read, so start it on another thread while the graph initializes; the first read then waits less or not at all
        thread(name = "PreferencesPreload") {
            getSharedPreferences("${packageName}_preferences", MODE_PRIVATE)
        }
        // The first use of Dispatchers.Main finds its factory with a ServiceLoader, which reads the APK
        thread(name = "MainDispatcherPreload") { Dispatchers.Main }

        val diGraphStartNs = System.nanoTime()
        graph.inject(this)
        val diGraphMs = (System.nanoTime() - diGraphStartNs) / 1_000_000

        if (!LogcatLogger.isInstalled) {
            val minLogPriority = when {
                networkPreferences.verboseLogging.get() -> LogPriority.VERBOSE
                BuildConfig.DEBUG -> LogPriority.DEBUG
                else -> LogPriority.INFO
            }
            LogcatLogger.install()
            LogcatLogger.loggers += AndroidLogcatLogger(minLogPriority)
        }

        // Asynchronously init expensive components for a faster cold start.
        appScope.launchIO {
            val asyncStartNs = System.nanoTime()
            val networkStartNs = System.nanoTime()
            networkHelper.value
            val networkMs = (System.nanoTime() - networkStartNs) / 1_000_000

            val sourcesStartNs = System.nanoTime()
            sourceManager.value
            val sourcesMs = (System.nanoTime() - sourcesStartNs) / 1_000_000

            val dbStartNs = System.nanoTime()
            database.value
            val dbMs = (System.nanoTime() - dbStartNs) / 1_000_000

            val downloadsStartNs = System.nanoTime()
            downloadManager.value
            val downloadsMs = (System.nanoTime() - downloadsStartNs) / 1_000_000

            val asyncTotalMs = (System.nanoTime() - asyncStartNs) / 1_000_000
            logcat(LogPriority.INFO) {
                "[Startup] App.asyncInit: total=${asyncTotalMs}ms " +
                    "(network=${networkMs}ms, sources=${sourcesMs}ms, db=${dbMs}ms, downloads=${downloadsMs}ms)"
            }
        }
        discordRpcManager.initialize()

        setupNotificationChannels()

        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppStart) {
            SyncDataJob.startNow(this@App)
        }

        val scope = ProcessLifecycleOwner.get().lifecycleScope

        // Show notification to disable Incognito Mode when it's enabled
        basePreferences.incognitoMode.changes()
            .onEach { enabled ->
                if (enabled) {
                    disableIncognitoReceiver.register()
                    notify(
                        Notifications.ID_INCOGNITO_MODE,
                        Notifications.CHANNEL_INCOGNITO_MODE,
                    ) {
                        setContentTitle(stringResource(MR.strings.pref_incognito_mode))
                        setContentText(stringResource(MR.strings.notification_incognito_text))
                        setSmallIcon(MaterialSymbolsR.drawable.rounded_eyeglasses_2)
                        setOngoing(true)

                        val pendingIntent = PendingIntent.getBroadcast(
                            this@App,
                            0,
                            Intent(ACTION_DISABLE_INCOGNITO_MODE).setPackage(BuildConfig.APPLICATION_ID),
                            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        setContentIntent(pendingIntent)
                    }
                } else {
                    disableIncognitoReceiver.unregister()
                    cancelNotification(Notifications.ID_INCOGNITO_MODE)
                }
            }
            .launchIn(scope)

        privacyPreferences.analytics
            .changes()
            .onEach(TelemetryConfig::setAnalyticsEnabled)
            .launchIn(scope)

        privacyPreferences.crashlytics
            .changes()
            .onEach(TelemetryConfig::setCrashlyticsEnabled)
            .launchIn(scope)

        setAppCompatDelegateThemeMode(uiPreferences.themeMode.get())

        // Updates widget update
        with(widgetManager) { init(scope) }

        val migratorStartNs = System.nanoTime()
        initializeMigrator()
        val migratorMs = (System.nanoTime() - migratorStartNs) / 1_000_000
        val totalMs = (System.nanoTime() - onCreateStartNs) / 1_000_000
        logcat(LogPriority.INFO) {
            "[Startup] App.onCreate: total=${totalMs}ms " +
                "(webViewUA=${webViewUaMs}ms, diGraph=${diGraphMs}ms, migrator=${migratorMs}ms)"
        }
    }

    private fun initializeMigrator() {
        val preference = preferenceStore.getInt(Preference.appStateKey("last_version_code"), 0)
        logcat { "Migration from ${preference.get()} to ${BuildConfig.VERSION_CODE}" }
        Migrator.initialize(
            old = preference.get(),
            new = BuildConfig.VERSION_CODE,
            migrations = migrations.toList(),
            onMigrationComplete = {
                logcat { "Updating last version to ${BuildConfig.VERSION_CODE}" }
                preference.set(BuildConfig.VERSION_CODE)
            },
        )
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(this).apply {
            val callFactoryLazy = lazy {
                networkHelper.value.client.newBuilder()
                    .addNetworkInterceptor(CrossSiteRedirectInterceptor)
                    .build()
            }
            // The default fetcher handles everything that isn't a manga/novel cover (extension
            // icons, tracker avatars, ...) - not source traffic, so exempt it from novel-source
            // rate limiting same as the other non-source consumers (see RateLimitExemptInterceptor).
            // MangaCoverFactory/MangaFactory below intentionally keep the raw, paced client since
            // covers ARE source traffic.
            val exemptCallFactoryLazy = lazy {
                networkHelper.value.client.rateLimitExempt().newBuilder()
                    .addNetworkInterceptor(CrossSiteRedirectInterceptor)
                    .build()
            }
            val coverCache = coverCache.value
            val sourceManager = sourceManager.value
            components {
                add(CoverThemeInterceptor(uiPreferences, coverCache))
                // NetworkFetcher.Factory
                add(OkHttpNetworkFetcherFactory(exemptCallFactoryLazy::value))
                // Decoder.Factory
                // SVG support
                add(coil3.svg.SvgDecoder.Factory())
                // Fetcher.Factory
                add(BufferedSourceFetcher.Factory())
                add(MangaCoverFetcher.MangaCoverFactory(callFactoryLazy, coverCache, sourceManager))
                add(MangaCoverFetcher.MangaFactory(callFactoryLazy, coverCache, sourceManager))
                add(MangaCoverFetcher.ChapterThumbnailFactory(callFactoryLazy, sourceManager))
                // Keyer
                add(MangaCoverKeyer(coverCache))
                add(MangaKeyer(coverCache))
                add(Keyer<ChapterThumbnailImage> { data, _ -> "chapter-thumbnail:${data.sourceId}:${data.url}" })
                // Interceptor
                add(CoverRequestInterceptor())
            }

            memoryCache(
                MemoryCache.Builder()
                    .maxSizePercent(context)
                    .build(),
            )

            crossfade((300 * this@App.animatorDurationScale).toInt())
            allowRgb565(DeviceUtil.isLowRamDevice(this@App))
            if (networkPreferences.verboseLogging.get()) logger(DebugLogger())

            // Coil spawns a new thread for every image load by default
            fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(8))
            decoderCoroutineContext(Dispatchers.IO.limitedParallelism(3))
        }
            .build()
    }

    override fun onStart(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStart(this)

        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppResume) {
            SyncDataJob.startNow(this@App)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStopped(this)
    }

    override fun getPackageName(): String {
        try {
            // Override the value passed as X-Requested-With in WebView requests
            val stackTrace = Thread.currentThread().stackTrace
            val isChromiumCall = stackTrace.any { trace ->
                trace.className.lowercase() in setOf("org.chromium.base.buildinfo", "org.chromium.base.apkinfo") &&
                    trace.methodName.lowercase() in setOf("getall", "getpackagename", "<init>")
            }

            if (isChromiumCall) return WebViewUtil.spoofedPackageName(applicationContext)
        } catch (_: Exception) {
        }

        return super.getPackageName()
    }

    private fun setupNotificationChannels() {
        try {
            Notifications.createChannels(this)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to modify notification channels" }
        }
    }

    private inner class DisableIncognitoReceiver : BroadcastReceiver() {
        private var registered = false

        override fun onReceive(context: Context, intent: Intent) {
            basePreferences.incognitoMode.set(false)
        }

        fun register() {
            if (!registered) {
                ContextCompat.registerReceiver(
                    this@App,
                    this,
                    IntentFilter(ACTION_DISABLE_INCOGNITO_MODE),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                registered = true
            }
        }

        fun unregister() {
            if (registered) {
                unregisterReceiver(this)
                registered = false
            }
        }
    }

    /**
     * Makes WebView start Chromium in one go on the UI thread. Newer WebViews start it in posted
     * steps; when the interceptor (or any caller) needs a WebView before those steps finish, they
     * finish at once and a later step finds nothing left, which crashes WebViews built with
     * asserts. Must run before anything loads WebView; without support it changes nothing.
     */
    @OptIn(WebViewCompat.ExperimentalAsyncStartUp::class)
    private fun useSynchronousWebViewStartup() {
        if (!WebViewFeature.isStartupFeatureSupported(
                this,
                WebViewFeature.STARTUP_FEATURE_SET_UI_THREAD_STARTUP_MODE_V2,
            )
        ) {
            return
        }
        try {
            ProcessGlobalConfig.apply(
                ProcessGlobalConfig().setUiThreadStartupModeV2(this, ProcessGlobalConfig.UI_THREAD_STARTUP_MODE_SYNC),
            )
        } catch (e: IllegalStateException) {
            logcat(LogPriority.WARN, e) { "WebView startup mode not applied; WebView was already loaded" }
        }
    }

    companion object {
        @Volatile
        internal var appStartNanoTime: Long = 0L

        internal fun elapsedSinceAppStartMs(): Long {
            val start = appStartNanoTime
            return if (start == 0L) 0L else (System.nanoTime() - start) / 1_000_000
        }
    }
}

private const val ACTION_DISABLE_INCOGNITO_MODE = "tachi.action.DISABLE_INCOGNITO_MODE"
