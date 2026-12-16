package tachiyomi.domain.download.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.interceptor.RateLimitSpec
import eu.kanade.tachiyomi.network.interceptor.RequestRateLimitPolicy
import eu.kanade.tachiyomi.network.interceptor.normalizedRateLimitHost
import eu.kanade.tachiyomi.network.interceptor.topPrivateDomainOrNull
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager

/**
 * Concrete [RequestRateLimitPolicy] backed by the app's sources and preferences. Resolves a
 * request's target host back to the source that owns it, then asks [RateLimitResolver] for the
 * configured spec.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SourceRateLimitPolicy(
    private val sourceManager: SourceManager,
    private val resolver: RateLimitResolver,
) : RequestRateLimitPolicy {

    @Volatile
    private var cachedByHost: Map<String, Long> = emptyMap()

    @Volatile
    private var cachedByDomain: Map<String, Long> = emptyMap()

    @Volatile
    private var cachedAtNanos: Long? = null

    override fun jsPluginOnly(): Boolean = resolver.isJsPluginOnly()

    override fun downloadsOnly(): Boolean = resolver.isDownloadsOnly()

    override fun specFor(host: String): RateLimitSpec {
        val normalized = host.normalizedRateLimitHost()
        val (byHost, byDomain) = indexes()
        val sourceId = byHost[normalized]
            // Not this source's baseUrl host exactly, but a subdomain of the same registrable
            // domain (e.g. baseUrl example.com, request to api.example.com) - pace it as the
            // same source. It still gets its own dispatch window in the interceptor (keyed by
            // the literal host string), so this is a separate limit that happens to share the
            // source's configured delay/jitter/permits, not a merged one.
            ?: byDomain[normalized.topPrivateDomainOrNull()]
            // No installed source claims this host at all - fall back to the global default
            // spec rather than exempting it. An unrecognized host used by an installed
            // extension (e.g. a CDN on an unrelated domain) is still a real, unknown site that
            // deserves conservative pacing by default.
            ?: run {
                logWouldThrottle(normalized, resolver.resolveDefaultIgnoringToggle())
                return resolver.resolveDefault()
            }

        logWouldThrottle(normalized, resolver.resolveIgnoringToggle(sourceId))
        return resolver.resolve(sourceId)
    }

    /**
     * Logs whether [host] would be paced if throttling were on, independent of whether it
     * actually is - so a request that's going through this (i.e. wasn't wrapped with
     * `rateLimitExempt()`) still leaves a trace even while someone has the throttling toggle off
     * for testing. Without this, disabling the toggle makes every real request return
     * [RateLimitSpec.NONE], which looks identical to a request that was properly exempted - the
     * one case this exists to catch.
     */
    private fun logWouldThrottle(host: String, hypothetical: RateLimitSpec) {
        if (hypothetical.delayMillis <= 0) return
        logcat(LogPriority.VERBOSE) {
            "rate-limit: $host would be throttled (delay=${hypothetical.delayMillis}ms, " +
                "permits=${hypothetical.permits}) - throttling toggle is currently " +
                (if (resolver.isThrottlingEnabled()) "ON" else "OFF")
        }
    }

    /**
     * [SourceManager.getRateLimitCandidates] re-derives its list from the full source map on
     * every call, and resolving a host requires parsing every source's baseUrl - fine once,
     * wasteful when redone on every single HTTP request a job fires off. The installed source
     * set only actually changes when an extension is installed/uninstalled, so a short cache is
     * safe: a newly installed source may use global defaults for up to [CACHE_TTL_NANOS].
     *
     * [SourceManager.isInitialized] guards against a narrower race: this interceptor is wired up
     * very early in app startup, before the source manager has necessarily finished loading
     * extensions. Caching whatever (possibly empty) list it returns before then for the full TTL
     * would miss a source's overrides for that whole window - so until the
     * source manager reports itself initialized, every call recomputes instead of caching.
     */
    private fun indexes(): Pair<Map<String, Long>, Map<String, Long>> {
        val now = System.nanoTime()
        cachedAtNanos?.let { cachedAt -> if (now - cachedAt < CACHE_TTL_NANOS) return cachedByHost to cachedByDomain }

        synchronized(this) {
            val recheckNow = System.nanoTime()
            cachedAtNanos?.let { cachedAt ->
                if (recheckNow - cachedAt < CACHE_TTL_NANOS) return cachedByHost to cachedByDomain
            }

            val hosts = sourceManager.getRateLimitCandidates()
                .mapNotNull { candidate ->
                    val host = candidate.baseUrl.toHttpUrlOrNull()?.host?.normalizedRateLimitHost()
                        ?: return@mapNotNull null
                    host to candidate.sourceId
                }
            // When plugins share a host or domain, keep the lowest source ID regardless of load order.
            cachedByHost = hosts
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, ids) -> ids.min() }
            cachedByDomain = hosts
                .mapNotNull { (host, sourceId) -> host.topPrivateDomainOrNull()?.let { it to sourceId } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, ids) -> ids.min() }
            cachedAtNanos = if (sourceManager.isInitialized.value) recheckNow else null
            return cachedByHost to cachedByDomain
        }
    }

    private companion object {
        const val CACHE_TTL_NANOS = 5_000_000_000L // 5 seconds
    }
}
