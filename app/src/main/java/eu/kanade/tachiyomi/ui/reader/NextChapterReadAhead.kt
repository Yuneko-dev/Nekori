package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

/** What the reader loads ahead for the chapter after the one on screen. */
internal enum class NextChapterAhead {
    NONE,

    /** Translate it ahead; that loads its pages first. */
    TRANSLATE,

    /** Load its pages, so opening it does not wait for the source. */
    LOAD,
}

internal fun nextChapterAhead(
    isPreview: Boolean,
    hasNextChapter: Boolean,
    isInfiniteScroll: Boolean,
    translateAhead: Boolean,
    loadAhead: Boolean,
    isNovelSource: Boolean,
): NextChapterAhead = when {
    isPreview || !hasNextChapter -> NextChapterAhead.NONE
    // Infinite scroll keeps the next chapter ready on its own, translation included.
    isInfiniteScroll -> NextChapterAhead.NONE
    translateAhead -> NextChapterAhead.TRANSLATE
    loadAhead && isNovelSource -> NextChapterAhead.LOAD
    else -> NextChapterAhead.NONE
}

/**
 * Whether the page of the chapter on screen is done loading, so a load ahead may start: it has
 * its text, or its load ended either way. Until then a load ahead would compete with it for a
 * source that serves one request at a time.
 */
internal fun isPageSettled(status: Page.State, hasText: Boolean): Boolean =
    hasText || status is Page.State.Ready || status is Page.State.Error

/**
 * Chapter page loads running ahead of the reader, by chapter id.
 *
 * Opening a chapter whose pages are still loading ahead waits for that load: starting a second
 * one would queue behind the first wherever the source allows one request at a time.
 */
internal class InFlightChapterLoads {

    private val loads = ConcurrentHashMap<Long, Deferred<Unit>>()

    /** Runs [load] for [chapterId], visible to [awaitIfLoading] until it ends. */
    suspend fun run(chapterId: Long, load: suspend () -> Unit) = coroutineScope {
        val running = async { load() }
        loads[chapterId] = running
        try {
            running.await()
        } finally {
            loads.remove(chapterId, running)
        }
    }

    /** Loads still tracked; finished ones must not stay. */
    internal val inFlightCount: Int get() = loads.size

    /** Waits for a load of [chapterId] in flight, if any. Its failure is not rethrown here. */
    suspend fun awaitIfLoading(chapterId: Long) {
        loads[chapterId]?.join()
    }
}
