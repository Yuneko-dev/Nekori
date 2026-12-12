package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.awaitInitialized
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalNovelSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Loader used to retrieve the [PageLoader] for a given chapter.
 */
class ChapterLoader(
    private val context: Context,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val manga: Manga,
    private val source: Source,
    private val jsPluginManager: JsPluginManager = Injekt.get(),
    private val sourceManager: tachiyomi.domain.source.service.SourceManager = Injekt.get(),
) {

    /**
     * Assigns the chapter's page loader and loads the its pages. Returns immediately if the chapter
     * is already loaded.
     */
    suspend fun loadChapter(chapter: ReaderChapter, forceFromSource: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (!forceFromSource && chapterIsReady(chapter)) return
        val generation = chapter.beginPageLoad()
        try {
            withIOContext {
                logcat { "Loading pages for ${chapter.chapter.name}${if (forceFromSource) " (from source)" else ""}" }
                val loader = getPageLoader(chapter, forceFromSource)
                if (!currentCoroutineContext().isActive) {
                    loader.recycle()
                    currentCoroutineContext().ensureActive()
                }
                if (!chapter.attachPageLoader(generation, loader)) {
                    loader.recycle()
                    throw CancellationException("Chapter load superseded")
                }
                chapter.withPageLoader(loader) {
                    val pages = loader.getPages()
                    currentCoroutineContext().ensureActive()
                    pages.onEach { it.chapter = chapter }
                    if (pages.isEmpty()) throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                    if (!chapter.completePageLoad(generation, loader, pages)) {
                        throw CancellationException("Chapter load superseded")
                    }
                }
            }
        } catch (error: Throwable) {
            val context = currentCoroutineContext()
            val owned = chapter.failPageLoad(generation, error, cancelled = !context.isActive)
            context.ensureActive()
            if (!owned && error !is CancellationException) {
                throw CancellationException("Chapter load superseded").apply { initCause(error) }
            }
            throw error
        }
    }

    /**
     * Checks [chapter] to be loaded based on present pages and loader in addition to state.
     */
    private fun chapterIsReady(chapter: ReaderChapter): Boolean {
        return chapter.state is ReaderChapter.State.Loaded && chapter.pageLoader != null
    }

    /**
     * Returns the page loader to use for this [chapter].
     */
    private suspend fun getPageLoader(chapter: ReaderChapter, forceFromSource: Boolean = false): PageLoader {
        val dbChapter = chapter.chapter
        val isDownloaded = !forceFromSource && downloadManager.isChapterDownloaded(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            manga.source,
            skipCache = true,
        )
        return when {
            isDownloaded -> DownloadPageLoader(
                chapter,
                manga,
                source,
                downloadManager,
                downloadProvider,
            )
            source is LocalNovelSource -> LocalNovelPageLoader(chapter, source, forceFromSource, manga.url)
            // Online novel sources return a no-fetch page list whose
            // URL their own fetchPageText consumes, so HttpPageLoader loads them (manga too).
            source is HttpSource -> HttpPageLoader(chapter, source)
            // Non-HttpSource novels (JS plugins, etc.). Exclude StubSource: a stub carries the
            // persisted isNovelSource flag but no fetchPageText impl, so it must fall through to
            // the resolution branch below (e.g. after process death before sourceManager inits).
            source.isNovelSource && source !is StubSource -> LocalNovelPageLoader(
                chapter,
                source,
                forceFromSource,
                manga.url,
            )
            source is StubSource -> {
                // Wait for sourceManager to finish combining all sources (KT ext + JS plugins)
                sourceManager.awaitInitialized()
                val resolvedSource = sourceManager.get(source.id)
                if (resolvedSource != null && resolvedSource !is StubSource) {
                    logcat { "ChapterLoader: StubSource ${source.id} resolved → ${resolvedSource.name}" }
                    return when {
                        resolvedSource is HttpSource -> HttpPageLoader(chapter, resolvedSource)
                        resolvedSource.isNovelSource -> LocalNovelPageLoader(
                            chapter,
                            resolvedSource,
                            forceFromSource,
                            manga.url,
                        )
                        else -> error(context.stringResource(MR.strings.loader_not_implemented_error))
                    }
                }

                // Fallback: try JS plugins directly
                val jsSource = jsPluginManager.getSource(source.id)
                    ?: run {
                        withTimeoutOrNull(5000L) {
                            jsPluginManager.jsSources.first { sources ->
                                sources.any { it.id == source.id }
                            }
                        }
                        jsPluginManager.getSource(source.id)
                    }
                if (jsSource != null && jsSource.isNovelSource) {
                    logcat { "ChapterLoader: StubSource ${source.id} resolved via JsPluginManager → ${jsSource.name}" }
                    LocalNovelPageLoader(chapter, jsSource, forceFromSource, manga.url)
                } else if (jsSource is HttpSource) {
                    logcat { "ChapterLoader: StubSource ${source.id} resolved via JsPluginManager → ${jsSource.name}" }
                    HttpPageLoader(chapter, jsSource)
                } else {
                    error(context.stringResource(MR.strings.source_not_installed, source.getNameForMangaInfo()))
                }
            }
            else -> error(context.stringResource(MR.strings.loader_not_implemented_error))
        }
    }
}
