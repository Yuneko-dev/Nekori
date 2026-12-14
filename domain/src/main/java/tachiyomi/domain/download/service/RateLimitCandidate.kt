package tachiyomi.domain.download.service

/** Associates a plugin's base URL with the source ID used for request pacing overrides. */
data class RateLimitCandidate(
    val sourceId: Long,
    val baseUrl: String,
)
