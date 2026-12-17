package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.Serializable
import org.jsoup.Jsoup

/** Official Nekori chapter contract. HTML is a payload, never a carrier for Nekori policy. */
@Serializable
data class ChapterContent(
    val state: String = "ready",
    val type: String = "novel",
    val html: String,
    val noCache: Boolean = false,
    val noPrefetch: Boolean = false,
    val checkpointMessage: String? = null,
    val origin: String? = null,
    val injectDocumentStartJavaScript: String? = null,
) {
    val isCheckpoint: Boolean get() = state == "checkpoint"

    /** A ready producer is usable only by an explicitly opted-in, fresh WebView document. */
    val isDocumentProducer: Boolean
        get() = state == "ready" && html.isBlank() && !injectDocumentStartJavaScript.isNullOrBlank()

    /** Detached policy that can outlive discarded no-cache HTML without retaining that payload. */
    val policy: ChapterContentPolicy
        get() = ChapterContentPolicy(
            state = state,
            type = type,
            noCache = noCache,
            noPrefetch = noPrefetch,
            checkpointMessage = checkpointMessage,
            origin = origin,
            injectDocumentStartJavaScript = injectDocumentStartJavaScript,
        )

    fun requireDownloadable() {
        check(!isCheckpoint) { checkpointMessage ?: "Chapter requires interaction" }
        check(state == "ready") { "Chapter is not ready for download" }
        check(!isDocumentProducer) { "Chapter requires a live document and has no offline text" }
    }

    companion object {
        /** Legacy HTML and offline content enter the same contract at this boundary. */
        fun fromLegacy(html: String, defaultContentType: String? = null): ChapterContent {
            val document = Jsoup.parse(html)
            val hasVideoMeta = document.selectFirst(
                "meta[name=nekori-chapter-type], meta[name=lnreader-chapter-type]",
            )?.attr("content") == "video"
            val type = when (defaultContentType) {
                "image" -> "image"
                "video" -> "video"
                "mixed" -> if (hasVideoMeta) "video" else "mixed"
                else -> if (hasVideoMeta) "video" else "novel"
            }
            return ChapterContent(
                html = html,
                type = type,
                noCache = document.selectFirst("meta#no-cache-marker") != null,
                noPrefetch = document.selectFirst("meta#no-prefetch-marker") != null,
            )
        }
    }
}

/** HTML-free chapter policy. An origin or script here is data, not a durable permission grant. */
@Serializable
data class ChapterContentPolicy(
    val state: String = "ready",
    val type: String = "novel",
    val noCache: Boolean = false,
    val noPrefetch: Boolean = false,
    val checkpointMessage: String? = null,
    val origin: String? = null,
    val injectDocumentStartJavaScript: String? = null,
) {
    val isCheckpoint: Boolean get() = state == "checkpoint"

    /** Restore a text payload without reinterpreting it as legacy policy markers. */
    fun withHtml(html: String): ChapterContent = ChapterContent(
        state = state,
        type = type,
        html = html,
        noCache = noCache,
        noPrefetch = noPrefetch,
        checkpointMessage = checkpointMessage,
        origin = origin,
        injectDocumentStartJavaScript = injectDocumentStartJavaScript,
    )
}
