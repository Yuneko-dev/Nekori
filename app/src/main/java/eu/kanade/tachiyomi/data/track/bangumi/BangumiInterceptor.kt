package eu.kanade.tachiyomi.data.track.bangumi

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.track.bangumi.dto.BGMOAuth
import eu.kanade.tachiyomi.data.track.bangumi.dto.isExpired
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

class BangumiInterceptor(private val bangumi: Bangumi) : Interceptor {

    private val json: Json by injectLazy()

    /**
     * OAuth object used for authenticated requests.
     */
    @Volatile
    private var oauth: BGMOAuth? = bangumi.restoreToken()

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()

        var currAuth: BGMOAuth = oauth ?: throw Exception("Not authenticated with Bangumi")

        if (currAuth.isExpired()) {
            currAuth = refreshToken(chain, currAuth)
        }

        return originalRequest.newBuilder()
            .header(
                "User-Agent",
                "Yuneko-dev/Nekori/v${BuildConfig.VERSION_NAME} (Android) (https://github.com/Yuneko-dev/Nekori)",
            )
            .addHeader("Authorization", "Bearer ${currAuth.accessToken}")
            .build()
            .let(chain::proceed)
    }

    private fun refreshToken(chain: Interceptor.Chain, expired: BGMOAuth): BGMOAuth = synchronized(this) {
        val current = oauth ?: expired
        if (!current.isExpired()) return@synchronized current

        val response = chain.proceed(BangumiApi.refreshTokenRequest(current.refreshToken!!))
        if (!response.isSuccessful) {
            response.close()
            return@synchronized current
        }
        with(json) { response.parseAs<BGMOAuth>() }.also(::newAuth)
        oauth ?: current
    }

    fun newAuth(oauth: BGMOAuth?) {
        this.oauth = if (oauth == null) {
            null
        } else {
            BGMOAuth(
                oauth.accessToken,
                oauth.tokenType,
                System.currentTimeMillis() / 1000,
                oauth.expiresIn,
                oauth.refreshToken,
                oauth.userId ?: this.oauth?.userId,
            )
        }

        bangumi.saveToken(this.oauth)
    }
}
