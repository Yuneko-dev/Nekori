package eu.kanade.tachiyomi.jsruntime

import com.facebook.react.bridge.Arguments
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Thrown when JavaScript rejects a call, carrying its original message and stack. */
class JsRuntimeException(
    message: String,
    val jsStack: String,
    val pluginErrorCode: String? = null,
    val httpStatus: Int? = null,
    val errorUrl: String? = null,
) : RuntimeException(message) {
    override fun toString(): String = buildString {
        append(super.toString())
        if (jsStack.isNotBlank()) {
            append("\nJavaScript stack:\n")
            append(jsStack)
        }
    }

    companion object {
        private const val META_PREFIX = "[NekoriPluginError:"

        internal fun fromRejection(message: String, rawStack: String): JsRuntimeException {
            if (!rawStack.startsWith(META_PREFIX)) {
                return JsRuntimeException(message, rawStack)
            }
            val newlineIdx = rawStack.indexOf('\n')
            val header = if (newlineIdx >= 0) rawStack.substring(0, newlineIdx) else rawStack
            if (!header.endsWith("]")) {
                return JsRuntimeException(message, rawStack)
            }
            val jsonBody = header.substring(META_PREFIX.length, header.length - 1)
            val meta = runCatching { Json.parseToJsonElement(jsonBody) as? JsonObject }.getOrNull()
                ?: return JsRuntimeException(message, rawStack)
            val cleanStack = if (newlineIdx >= 0) rawStack.substring(newlineIdx + 1) else ""
            return JsRuntimeException(
                message = message,
                jsStack = cleanStack,
                pluginErrorCode = meta["code"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
                httpStatus = meta["status"]?.jsonPrimitive?.intOrNull,
                errorUrl = meta["url"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            )
        }
    }
}

/**
 * The Kotlin end of the command protocol.
 *
 * ```
 * Kotlin call()  →  id = next()          JS  onCommand(cmd)
 *                   pending[id] = cont    →  run handler
 *                   emitOnCommand(cmd)    →  resolve(id, payload) / reject(id, message, stack)
 *                   suspend              ←   resume pending.remove(id)
 * ```
 *
 * An `object`, not an instance: React Native is a process-wide singleton (see [ReactHostHolder]), so
 * two dispatchers would mean two id spaces feeding one JS subscriber.
 *
 * **`ready` exists because a started host is not a subscribed one.** `ReactHost.start()` completing
 * means the bundle evaluated; it says nothing about whether JS has attached its `onCommand`
 * listener. A command emitted in that window is delivered to nobody and the caller suspends until
 * its timeout. So JS calls [onJsReady] after subscribing, and [call] waits for it.
 */
internal object JsCallDispatcher {

    private data class PendingCall(
        val continuation: CancellableContinuation<String>,
        val state: JsInvocationState,
    )

    private val pending = ConcurrentHashMap<String, PendingCall>()
    private val nextId = AtomicLong()

    @Volatile
    private var module: NativeHostApiModule? = null

    /**
     * Created once and never replaced.
     *
     * An earlier version reset this in [detach], reasoning that a torn-down instance invalidates the
     * signal. React Native invalidates and recreates the TurboModule during startup, so the reset ran
     * *after* JavaScript had already called `ready()` — leaving `awaitReady` waiting on a fresh
     * deferred that nothing would ever complete, and every call timing out at 15 s while the JS logs
     * showed a bootstrap that had plainly succeeded. React Native is a process-wide singleton here
     * ([ReactHostHolder]); a genuine instance teardown means restarting the process.
     */
    private val jsReady = CompletableDeferred<Unit>()

    val isJsReady: Boolean get() = jsReady.isCompleted

    /** Called from [NativeHostApiModule]'s constructor — the TurboModule is created by React Native. */
    fun attach(module: NativeHostApiModule) {
        this.module = module
    }

    fun detach(module: NativeHostApiModule) {
        if (this.module === module) {
            this.module = null
        }
    }

    /** JS has subscribed to `onCommand` and can receive work. */
    fun onJsReady() {
        jsReady.complete(Unit)
    }

    suspend fun awaitReady(timeoutMillis: Long) {
        if (jsReady.isCompleted) return
        try {
            withTimeout(timeoutMillis) { jsReady.await() }
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException(
                "JavaScript did not signal ready within $timeoutMillis ms — the bundle evaluated but " +
                    "never called NativeHostApi.ready()",
                e,
            )
        }
    }

    suspend fun call(method: String, payloadJson: String, sessionId: String? = null): String =
        suspendCancellableCoroutine { continuation ->
            val id = nextId.updateAndGet {
                check(it < Long.MAX_VALUE) { "JavaScript request id space exhausted" }
                it + 1
            }.toString()
            val target = module
            val state = JsInvocationState(
                emit = { cancel ->
                    checkNotNull(target) { "NativeHostApi is not registered" }.emitCommand(
                        Arguments.createMap().apply {
                            putString("kind", if (cancel) "cancel" else "invoke")
                            putString("id", id)
                            if (!cancel) {
                                putString("method", method)
                                putString("args", payloadJson)
                                sessionId?.let { putString("sessionId", it) }
                            }
                        },
                    )
                },
                onCancelFailure = { logcat { "Could not deliver JavaScript cancellation" } },
            )
            val record = PendingCall(continuation, state)
            pending[id] = record
            continuation.invokeOnCancellation {
                pending.remove(id, record)
                state.cancel() // Non-suspending; never acquires a plugin/settings/writer lock.
            }
            try {
                state.send { continuation.isActive }
            } catch (error: Exception) {
                if (pending.remove(id, record)) continuation.resumeWithException(error)
            }
        }

    fun resolve(id: String, payload: String) {
        // A missing id means the call was cancelled or already completed — including a duplicate
        // resolve from JS. Dropping it is correct; resuming twice would crash the coroutine machinery
        // and crashing on a benign race would be worse than the race.
        val record = pending.remove(id) ?: run {
            logcat { "Dropping resolve for unknown call id $id" }
            return
        }
        record.state.complete()
        record.continuation.resume(payload)
    }

    fun reject(id: String, message: String, stack: String) {
        val record = pending.remove(id) ?: run {
            logcat { "Dropping reject for unknown call id $id" }
            return
        }
        record.state.complete()
        record.continuation.resumeWithException(JsRuntimeException.fromRejection(message, stack))
    }

    /** Visible for tests: no call may outlive its answer. */
    fun pendingCount(): Int = pending.size
}
