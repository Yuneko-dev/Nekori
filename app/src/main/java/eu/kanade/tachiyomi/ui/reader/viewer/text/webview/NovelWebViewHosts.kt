package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Reader fallback containment only; individual resource handlers still authorize their routes. */
internal object NovelWebViewHosts {
    fun isAppOwned(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
        // Custom fonts share the reader host; chapter assets use a dedicated host to avoid path collisions.
        return host == "nekori.reader" || host == "nekori.background" || host == NovelWebViewImageCache.ASSET_HOST
    }
}
