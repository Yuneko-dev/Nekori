package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterMeta

/** External document boundary only. Stored work/chapter identity bytes are never rewritten. */
internal suspend fun resolvePluginChapterDocumentBase(
    context: JsSource.DocumentContext,
    chapterPath: String,
    workPath: String?,
): String {
    val source = context.source
    check(source.isCurrent(context)) { "Plugin chapter context expired" }
    val chapterUrl = source.resolveUrl(chapterPath, isNovel = false)
    val workUrl = workPath?.let { source.resolveUrl(it, isNovel = true) }
    check(source.isCurrent(context)) { "Plugin chapter context expired" }
    return NovelWebViewChapterMeta.resolveWebViewBaseUrl(chapterUrl, workUrl, context.metadata.baseUrl)
        ?: NovelWebViewChapterMeta.READER_DOCUMENT_BASE_URL
}
