package eu.kanade.tachiyomi.extension.model

object Extension {
    data class JsPlugin(
        val name: String,
        val pkgName: String,
        val versionName: String,
        val lang: String,
        val contentWarning: Int,
        val defaultContentType: String,
        val sources: List<Source>,
        val iconUrl: String,
        val repoUrl: String,
        val repoName: String?,
        val isObsolete: Boolean,
        val isInstalled: Boolean,
        val hasUpdate: Boolean,
    ) {
        val isMixedRating: Boolean get() = contentWarning == 2
        val isNsfw: Boolean get() = isMixedRating || contentWarning == 3
    }

    data class Source(
        val id: Long,
        val name: String,
        val baseUrl: String,
    )
}
