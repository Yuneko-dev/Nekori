package eu.kanade.tachiyomi.jsruntime

import android.content.Context
import com.facebook.react.ReactHost
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint
import com.facebook.react.defaults.DefaultReactHost
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.facebook.react.jstasks.HeadlessJsTaskContext
import com.facebook.react.soloader.OpenSourceMergedSoMapping
import com.facebook.soloader.SoLoader
import com.margelo.nitro.NitroModulesPackage
import com.margelo.nitro.buffer.NitroBufferPackage
import com.margelo.nitro.quickcrypto.QuickCryptoPackage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

/**
 * Owns the single React Native instance for the process.
 *
 * There is no React UI here: no `ReactActivity`, no `ReactRootView`, no Fabric surface. React Native
 * is present only to run LNReader-compatible plugin JavaScript on Hermes with npm libraries resolved
 * by Metro. Everything the rest of the app touches goes through [JsRuntime]; this class and the
 * `com.facebook.react` types it names must not escape `:js-runtime`.
 */
internal class ReactHostHolder(
    context: Context,
    private val packages: List<ReactPackage> = emptyList(),
) {

    private val appContext = context.applicationContext

    fun isStarted(): Boolean = host != null

    /**
     * Starts the React Native instance, or returns the running one.
     *
     * Safe to call concurrently: the double-check around the lock means N callers racing on first
     * use produce one host, and every later call is a volatile read with no locking.
     *
     * The lock and the host live in the companion, not on the instance, because React Native is a
     * process-wide singleton whether we like it or not — `DefaultReactHost` caches its host in a
     * static field and returns it for every later call, and `ReactNativeFeatureFlags.override`
     * refuses to run twice. Per-instance state would let two holders race into that.
     */
    suspend fun ensureStarted(): ReactHost {
        host?.let { return it }
        return mutex.withLock {
            host ?: startHost().also { host = it }
        }
    }

    /**
     * Runs on [Dispatchers.IO] deliberately. `SoLoader.init` unpacks and links native libraries, and
     * [com.facebook.react.interfaces.TaskInterface.waitForCompletion] blocks — React Native's own
     * documentation warns that awaiting it on the UI thread deadlocks.
     */
    private suspend fun startHost(): ReactHost = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()

        // Latched separately from `host`, because these two calls are not retryable: SoLoader
        // tolerates re-init, but ReactNativeFeatureFlags.override throws "Feature flags cannot be
        // overridden more than once". Tying them to `host` would mean a failed start leaves the
        // latch open, and the retry dies on the override instead of the real cause.
        var soLoaderMs = 0L
        var newArchMs = 0L
        if (!nativeInitDone) {
            val soLoaderStartNs = System.nanoTime()
            SoLoader.init(appContext, OpenSourceMergedSoMapping)
            soLoaderMs = (System.nanoTime() - soLoaderStartNs) / 1_000_000

            // `newArchEnabled=true` in gradle.properties is a *build* flag; the runtime flags are
            // separate and must be set in code. Without this, `ReactHostImpl.getOrCreateStartTask`
            // asserts "enableBridgelessArchitecture FeatureFlag must be set to start ReactNative".
            // It also loads libappmodules.so, which autolinking codegen produced.
            val newArchStartNs = System.nanoTime()
            DefaultNewArchitectureEntryPoint.load()
            newArchMs = (System.nanoTime() - newArchStartNs) / 1_000_000

            nativeInitDone = true
        }

        val createHostStartNs = System.nanoTime()
        val reactHost = DefaultReactHost.getDefaultReactHost(
            context = appContext,
            // These packages load JNI libraries, so construct them after SoLoader initialization.
            packageList = packages + listOf(NitroModulesPackage(), NitroBufferPackage(), QuickCryptoPackage()),
            // Only consulted when a Metro dev server is in play, which it never is here.
            jsMainModulePath = JS_MAIN_MODULE_PATH,
            // Defaults to ReactBuildConfig.DEBUG. Left at the default, a debug build would try to
            // reach a packager that this setup deliberately does not run — the JS bundle is compiled
            // into the APK for every variant (`debuggableVariants = emptyList()`).
            useDevSupport = false,
            // The default is `{ throw it }`, which rethrows on React Native's own thread and takes
            // the process down with SIGABRT. For a headless runtime that is wrong twice over: there
            // is no UI to protect, and a JavaScript fault should surface as a failed call, not as an
            // app crash. Pending calls are failed instead.
            exceptionHandler = { error ->
                logcat(LogPriority.ERROR, error) { "React Native reported an unhandled exception" }
            },
        )
        val createHostMs = (System.nanoTime() - createHostStartNs) / 1_000_000

        val bundleStartNs = System.nanoTime()
        val task = reactHost.start()
        val completed = task.waitForCompletion(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        check(completed) { "React Native did not start within $START_TIMEOUT_SECONDS s" }
        task.getError()?.let { throw IllegalStateException("React Native failed to start", it) }
        val bundleStartMs = (System.nanoTime() - bundleStartNs) / 1_000_000

        val headlessTaskStartNs = System.nanoTime()
        withContext(Dispatchers.Main.immediate) {
            val reactContext = checkNotNull(reactHost.currentReactContext) {
                "React Native started without creating a ReactContext"
            }
            HeadlessJsTaskContext.getInstance(reactContext).startTask(
                HeadlessJsTaskConfig(
                    taskKey = HEADLESS_TASK_KEY,
                    data = Arguments.createMap(),
                    timeout = 0,
                    isAllowedInForeground = true,
                ),
            )
        }
        val headlessTaskMs = (System.nanoTime() - headlessTaskStartNs) / 1_000_000

        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        logcat(LogPriority.INFO) {
            "[Startup] ReactNative.host: total=${elapsedMs}ms " +
                "(soLoader=${soLoaderMs}ms, newArch=${newArchMs}ms, createHost=${createHostMs}ms, " +
                "bundleStart=${bundleStartMs}ms, headlessTask=${headlessTaskMs}ms)"
        }

        reactHost
    }

    private companion object {
        const val JS_MAIN_MODULE_PATH = "src/index"
        const val HEADLESS_TASK_KEY = "NekoriJsRuntime"
        const val START_TIMEOUT_SECONDS = 30L

        val mutex = Mutex()

        @Volatile
        var host: ReactHost? = null

        @Volatile
        var nativeInitDone: Boolean = false
    }
}
