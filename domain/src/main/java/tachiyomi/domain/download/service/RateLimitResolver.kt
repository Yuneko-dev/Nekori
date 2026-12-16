package tachiyomi.domain.download.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.interceptor.RateLimitSpec

/**
 * Resolves the rate-limit spec for a source from global defaults and any per-source override.
 *
 * Jitter randomization happens in the interceptor at the point a wait is actually enforced, not
 * here - with request bursts (permits > 1), most calls resolve a spec without ever waiting, so
 * randomizing per-resolve would be meaningless for those and wrong for the ones that do wait.
 */
@Inject
@SingleIn(AppScope::class)
class RateLimitResolver(
    private val prefs: NovelDownloadPreferences,
) {
    fun resolve(sourceId: Long): RateLimitSpec {
        if (!prefs.enableRequestThrottling().get()) return RateLimitSpec.NONE

        return resolveIgnoringToggle(sourceId)
    }

    /**
     * The spec applied to a host that isn't recognized as any installed source's baseUrl or a
     * domain-suffix match of one - e.g. a host an extension calls that [SourceRateLimitPolicy]
     * can't attribute to a specific source. Falls back to the same global defaults a source
     * without an override would get, rather than [RateLimitSpec.NONE] - an unrecognized host is
     * an unknown risk, not a known-safe one, so it shouldn't be exempt from throttling by default.
     */
    fun resolveDefault(): RateLimitSpec {
        if (!prefs.enableRequestThrottling().get()) return RateLimitSpec.NONE

        return resolveDefaultIgnoringToggle()
    }

    /**
     * Same as [resolve], but ignoring [NovelDownloadPreferences.enableRequestThrottling] - the
     * spec [sourceId] would get if throttling were on. Exists purely for
     * [SourceRateLimitPolicy]'s diagnostic logging: the toggle being off makes every real request
     * come back as [RateLimitSpec.NONE], which would otherwise hide a host that's going through
     * the paced client (i.e. wasn't exempted via `rateLimitExempt()`) but happens to only be
     * getting caught right now because someone has throttling disabled for testing.
     */
    fun resolveIgnoringToggle(sourceId: Long): RateLimitSpec {
        val override = prefs.getSourceOverride(sourceId)
        val (delay, jitter, permits) = if (override?.enabled == true) {
            Triple(
                override.delayMillis ?: prefs.requestDelay().get(),
                override.jitterMillis ?: prefs.requestJitter().get(),
                override.permits ?: prefs.requestPermits().get(),
            )
        } else {
            Triple(prefs.requestDelay().get(), prefs.requestJitter().get(), prefs.requestPermits().get())
        }

        return RateLimitSpec(
            delayMillis = delay.toLong().coerceAtLeast(0L),
            jitterMillis = jitter.toLong(),
            permits = permits.coerceAtLeast(1),
        )
    }

    /** Toggle-ignoring twin of [resolveDefault] - see [resolveIgnoringToggle]. */
    fun resolveDefaultIgnoringToggle(): RateLimitSpec = RateLimitSpec(
        delayMillis = prefs.requestDelay().get().toLong(),
        jitterMillis = prefs.requestJitter().get().toLong(),
        permits = prefs.requestPermits().get().coerceAtLeast(1),
    )

    /** Whether the user currently has request throttling enabled at all. */
    fun isThrottlingEnabled(): Boolean = prefs.enableRequestThrottling().get()

    /**
     * Whether throttling is scoped to plugin JavaScript requests only. Only meaningful while
     * throttling is on at all - with the toggle off nothing is paced either way.
     */
    fun isJsPluginOnly(): Boolean = prefs.throttleJsPluginOnly().get()

    fun isDownloadsOnly(): Boolean = prefs.throttleDownloadsOnly().get()
}
