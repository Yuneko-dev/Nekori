package tachiyomi.domain.library.model

/** How well a novel fits a wish of the user, from 0 to 100. */
data class LibraryAiRank(
    val score: Int,
    val reason: String,
)
