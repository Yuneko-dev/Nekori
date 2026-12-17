package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities

/** Decisions must be made before HTML is discarded; unknown policy is not cache authorization. */
internal object ReaderChapterPolicy {
    /** A local document has no plugin request owner. Neither direction may inherit the other scope. */
    fun sharesRequestContext(current: JsSource.DocumentContext?, next: JsSource.DocumentContext?): Boolean =
        current?.sourceEpoch == next?.sourceEpoch &&
            current?.settingsStamp == next?.settingsStamp &&
            current?.sessionId == next?.sessionId

    /** Offline HTML alone never starts the plugin; active origin/script checks must still use a live policy. */
    fun downloadNeedsLivePolicy(policy: ChapterContentPolicy, localVideo: Boolean, isAppend: Boolean): Boolean =
        !localVideo && (policy.origin != null || (!isAppend && policy.injectDocumentStartJavaScript != null))

    fun translationCacheAllowed(policy: ChapterContentPolicy?): Boolean =
        policy != null &&
            !policy.noCache &&
            !policy.isCheckpoint &&
            ContentTypeCapabilities.allowsChapterTranslate(policy.type)

    /** Ahead translation hands its result over through persistent locator cache only. */
    fun translationAheadAllowed(policy: ChapterContentPolicy?): Boolean =
        translationCacheAllowed(policy) && policy?.noPrefetch == false
}
