package eu.kanade.tachiyomi.network

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.CloudflareVerifier
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.network.interceptor.DomainForwardingInterceptor
import eu.kanade.tachiyomi.network.interceptor.PerHostDynamicRateLimitInterceptor
import eu.kanade.tachiyomi.network.interceptor.RequestRateLimitPolicy
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.markJsPluginOrigin
import eu.kanade.tachiyomi.network.interceptor.markPluginDomainForwarding
import kotlinx.coroutines.CoroutineScope
import mihon.core.metro.AppCoroutineScope
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Inject
@SingleIn(AppScope::class)
class NetworkHelper(
    private val context: Context,
    private val preferences: NetworkPreferences,
    @AppCoroutineScope private val scope: CoroutineScope,
    rateLimitPolicy: Lazy<RequestRateLimitPolicy>,
    /** Shows a Cloudflare check to the person when the hidden attempt cannot pass it. */
    private val cloudflareVerifier: Lazy<CloudflareVerifier> = lazyOf(CloudflareVerifier.NONE),
) {

    val cookieJar = AndroidCookieJar()

    val rateLimitInterceptor = PerHostDynamicRateLimitInterceptor(rateLimitPolicy::value)
    val domainForwarding = DomainForwarding(preferences.domainForwarding)

    private fun clientBuilder(): OkHttpClient.Builder {
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .connectTimeout(30.seconds)
            .readTimeout(30.seconds)
            .callTimeout(2.minutes)
            .cache(
                Cache(
                    directory = File(context.cacheDir, "network_cache"),
                    maxSize = 5L * 1024 * 1024, // 5 MiB
                ),
            )
            .addInterceptor(DomainForwardingInterceptor(domainForwarding))
            .addInterceptor(UncaughtExceptionInterceptor())
            .addInterceptor(UserAgentInterceptor(::defaultUserAgentProvider))
            .addInterceptor(rateLimitInterceptor)
            .addNetworkInterceptor(AdditionalCookieInterceptor())

        if (preferences.verboseLogging.get()) {
            val httpLoggingInterceptor = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.HEADERS
                redactHeader("Authorization")
                redactHeader("Auth")
                redactHeader("Cookie")
                redactHeader("Set-Cookie")
            }
            builder.addNetworkInterceptor(httpLoggingInterceptor)
        }

        when (preferences.dohProvider.get()) {
            PREF_DOH_CLOUDFLARE -> builder.dohCloudflare()
            PREF_DOH_GOOGLE -> builder.dohGoogle()
            PREF_DOH_ADGUARD -> builder.dohAdGuard()
            PREF_DOH_QUAD9 -> builder.dohQuad9()
            PREF_DOH_ALIDNS -> builder.dohAliDNS()
            PREF_DOH_DNSPOD -> builder.dohDNSPod()
            PREF_DOH_360 -> builder.doh360()
            PREF_DOH_QUAD101 -> builder.dohQuad101()
            PREF_DOH_MULLVAD -> builder.dohMullvad()
            PREF_DOH_CONTROLD -> builder.dohControlD()
            PREF_DOH_NJALLA -> builder.dohNajalla()
            PREF_DOH_SHECAN -> builder.dohShecan()
        }

        return builder.socketFactory(RoutingSocketFactory { preferences.dpiBypass.get() })
    }

    val client: OkHttpClient by lazy {
        clientBuilder()
            .addInterceptor(
                CloudflareInterceptor(context, cookieJar, scope, ::defaultUserAgentProvider) {
                    cloudflareVerifier.value
                },
            )
            .build()
    }

    /**
     * The client the JS runtime hands to React Native's networking, so plugin traffic is
     * distinguishable from the app's own requests to the same hosts (see [markJsPluginOrigin]).
     * Derived from [client], so it shares its connection pool, cache, cookie jar and interceptors.
     */
    val jsPluginClient: OkHttpClient by lazy { client.markJsPluginOrigin() }

    /**
     * Client for plugin-owned chapter media (video segments, embedded/reader images). Applies
     * plugin-scoped [DomainForwarding] without tagging [JsPluginOrigin], so JS-plugin-only rate
     * limiting paces Hermes plugin calls without stalling hundreds of media subresource fetches.
     */
    val pluginMediaClient: OkHttpClient by lazy { client.markPluginDomainForwarding() }

    fun defaultUserAgentProvider() = preferences.defaultUserAgent.get().trim()
}
