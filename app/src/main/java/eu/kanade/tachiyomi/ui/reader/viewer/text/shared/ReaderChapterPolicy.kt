package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities

/** Decisions must be made before HTML is discarded; unknown policy is not cache authorization. */
internal object ReaderChapterPolicy {
    /** Bytes may be downloaded while their document still belongs to the active reader workflow. */
    fun isReaderContext(context: JsSource.DocumentContext?, source: JsSource?, sourceId: Long): Boolean =
        context != null && source != null && context.source === source && source.id == sourceId &&
            context.sessionId != null && source.isCurrent(context)

    /** Different live contexts still require navigation; an offline document is activated explicitly. */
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
