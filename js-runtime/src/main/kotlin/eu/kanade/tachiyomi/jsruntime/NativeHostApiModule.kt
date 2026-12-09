package eu.kanade.tachiyomi.jsruntime

import android.util.Base64
import com.facebook.proguard.annotations.DoNotStrip
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.turbomodule.core.interfaces.TurboModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.security.SecureRandom

/**
 * The native half of the TurboModule declared by `specs/NativeHostApi.ts`.
 *
 * Codegen runs once in `:app`, where its C++ registration is linked into `libappmodules.so`.
 * Generating the Java base class again in this library creates a duplicate class that debug D8
 * tolerates but release R8 rejects. This implementation therefore declares the generated method
 * signatures directly; instrumented bridge tests exercise the complete contract.
 */
internal class NativeHostApiModule(
    reactContext: ReactApplicationContext,
    private val userAgentProvider: () -> String,
) : ReactContextBaseJavaModule(reactContext), TurboModule {

    private val pluginStorage = PluginStorage(reactContext)
    private val webViewFetcher = HiddenWebViewFetcher.get(reactContext, userAgentProvider)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        JsCallDispatcher.attach(this)
    }

    override fun getName(): String = NAME

    fun emitCommand(command: ReadableMap) {
        checkNotNull(mEventEmitterCallback) { "NativeHostApi event emitter is not attached" }
            .invoke("onCommand", command)
    }

    @ReactMethod
    @DoNotStrip
    fun ready() {
        JsCallDispatcher.onJsReady()
    }

    @ReactMethod
    @DoNotStrip
    fun resolve(id: String, payload: String) {
        JsCallDispatcher.resolve(id, payload)
    }

    @ReactMethod
    @DoNotStrip
    fun reject(id: String, message: String, stack: String) {
        JsCallDispatcher.reject(id, message, stack)
    }

    @ReactMethod(isBlockingSynchronousMethod = true)
    @DoNotStrip
    fun getRandomBase64(byteLength: Double): String {
        val size = byteLength.toInt()
        require(byteLength == size.toDouble() && size in 0..MAX_RANDOM_BYTES) {
            "getRandomValues length must be an integer between 0 and $MAX_RANDOM_BYTES"
        }
        return ByteArray(size)
            .also(SECURE_RANDOM::nextBytes)
            .let { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    @ReactMethod(isBlockingSynchronousMethod = true)
    @DoNotStrip
    fun getUserAgent(): String = userAgentProvider()

    @ReactMethod
    @DoNotStrip
    fun loadPluginStorage(pluginId: String, promise: Promise) {
        runCatching { pluginStorage.load(pluginId) }
            .onSuccess { promise.resolve(it) }
            .onFailure { promise.reject("PLUGIN_STORAGE_LOAD", it.message, it) }
    }

    @ReactMethod
    @DoNotStrip
    fun applyPluginStorageMutation(pluginId: String, mutationJson: String, promise: Promise) {
        runCatching { pluginStorage.apply(pluginId, mutationJson) }
            .onSuccess { promise.resolve(null) }
            .onFailure { promise.reject("PLUGIN_STORAGE_WRITE", it.message, it) }
    }

    /**
     * Loads [url] in the shared hidden WebView; see [HiddenWebViewFetcher]. The JavaScript side
     * has already checked the URL against the plugin's site. Resolves with
     * `{"ok", "url", "title", "html"}` as JSON.
     */
    @ReactMethod
    @DoNotStrip
    fun fetchViaWebview(
        url: String,
        waitForSelector: String,
        timeoutMs: Double,
        settleMs: Double,
        userAgent: String,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val result = webViewFetcher.fetch(
                    url = url,
                    waitForSelector = waitForSelector.ifBlank { null },
                    timeoutMs = WebViewFetchPolicy.timeoutMs(timeoutMs),
                    settleMs = WebViewFetchPolicy.settleMs(settleMs),
                    userAgent = userAgent.ifBlank { null },
                )
                promise.resolve(
                    buildJsonObject {
                        put("ok", JsonPrimitive(result.ok))
                        put("url", JsonPrimitive(result.url))
                        put("title", JsonPrimitive(result.title))
                        put("html", JsonPrimitive(result.html))
                    }.toString(),
                )
            } catch (e: CancellationException) {
                promise.reject("WEBVIEW_FETCH_CANCELLED", "fetchViaWebview was cancelled", e)
                throw e
            } catch (e: Throwable) {
                promise.reject("WEBVIEW_FETCH", e.message ?: e.toString(), e)
            }
        }
    }

    override fun invalidate() {
        scope.cancel()
        JsCallDispatcher.detach(this)
        super.invalidate()
    }

    companion object {
        const val NAME = "NativeHostApi"
        private const val MAX_RANDOM_BYTES = 65_536
        private val SECURE_RANDOM = SecureRandom()
    }
}
