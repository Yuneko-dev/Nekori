package eu.kanade.tachiyomi.data.track.anilist.dto

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

@Serializable
data class ALOAuth(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    @EncodeDefault
    val expires: Long = Clock.System.now().plus(365.days).toEpochMilliseconds(),
    @SerialName("expires_in")
    val expiresIn: Long = 31536000000L,
) {
    fun isExpired() = Clock.System.now().plus(1.minutes).toEpochMilliseconds() > expires
}
