package eu.kanade.tachiyomi.network.interceptor

import java.util.concurrent.ConcurrentHashMap

/**
 * Shows a Cloudflare check to the person, so they can complete it themselves. Provided by the
 * app, which knows whether it can show a screen. Nothing here clicks or solves the check.
 */
fun interface CloudflareVerifier {

    enum class Result {
        /** A `cf_clearance` cookie other than the old one now exists for the host. */
        PASSED,

        /** The person closed the screen, it timed out, or the call was cancelled. */
        DECLINED,

        /** No screen could be shown, for example because the app is in the background. */
        NOT_SHOWN,
    }

    /**
     * Blocks until the check on [url] is passed or given up. The page loads with [userAgent];
     * [oldClearance] is the `cf_clearance` value before, if any. [isCancelled] turning true
     * ends the wait with [Result.DECLINED].
     */
    fun verify(
        url: String,
        userAgent: String,
        oldClearance: String?,
        isCancelled: () -> Boolean,
    ): Result

    companion object {
        /** For when the app provides no screen. */
        val NONE = CloudflareVerifier { _, _, _, _ -> Result.NOT_SHOWN }
    }
}

/**
 * Lets one person-visible check run per host at a time, and pauses asking for a host after the
 * person closed its check, so a burst of requests does not reopen it.
 */
class CloudflareVerificationGate(
    private val declineCooldownMs: Long = DECLINE_COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val locks = ConcurrentHashMap<String, Any>()
    private val declinedAt = ConcurrentHashMap<String, Long>()

    /**
     * Whether a request for [host] should be sent again. While another request's check for the
     * host runs, this waits for it; then [alreadyPassed] tells whether that one passed. If not,
     * and the host was not declined within the cooldown, [ask] shows the check.
     */
    fun verify(
        host: String,
        alreadyPassed: () -> Boolean,
        ask: () -> CloudflareVerifier.Result,
    ): Boolean {
        val lock = locks.computeIfAbsent(host) { Any() }
        synchronized(lock) {
            if (alreadyPassed()) return true
            val declined = declinedAt[host]
            if (declined != null && clock() - declined < declineCooldownMs) return false
            return when (ask()) {
                CloudflareVerifier.Result.PASSED -> {
                    declinedAt.remove(host)
                    true
                }
                CloudflareVerifier.Result.DECLINED -> {
                    declinedAt[host] = clock()
                    false
                }
                CloudflareVerifier.Result.NOT_SHOWN -> false
            }
        }
    }

    companion object {
        const val DECLINE_COOLDOWN_MS = 30_000L
    }
}

/** The `cf_clearance` value in a `Cookie` header such as `CookieManager.getCookie` gives. */
fun cfClearanceIn(cookieHeader: String?): String? =
    cookieHeader
        ?.split(';')
        ?.map { it.trim() }
        ?.firstOrNull { it.startsWith("cf_clearance=") }
        ?.substringAfter('=')
        ?.takeIf { it.isNotEmpty() }

/** Whether [current] is a clearance the check produced, not the [old] one or none. */
fun isNewClearance(current: String?, old: String?): Boolean = current != null && current != old
