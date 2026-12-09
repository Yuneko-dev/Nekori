package eu.kanade.tachiyomi.ui.browse.source.check

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import tachiyomi.domain.source.model.Source
import tachiyomi.source.local.isLocalNovel

/**
 * The sources to check, each once: the Sources list repeats the last used source (and pinned ones)
 * under their own headers. The local source makes no network calls and is left out.
 */
fun sourcesToCheck(listed: List<Source>): List<Source> =
    listed.filterNot { it.isLocalNovel() }.distinctBy { it.id }

/** The two calls a source check makes: its first popular page, then one novel's chapter list. */
interface SourceProbe {
    suspend fun firstPage(): List<SManga>
    suspend fun chapters(manga: SManga): List<SChapter>
}

sealed interface SourceCheckStatus {
    data object Waiting : SourceCheckStatus
    data object Checking : SourceCheckStatus

    /** The run was stopped before this source was checked. */
    data object NotChecked : SourceCheckStatus

    data class Ok(val novels: Int, val chapters: Int, val millis: Long) : SourceCheckStatus

    sealed interface Problem : SourceCheckStatus {
        val millis: Long
    }

    data class NoNovels(override val millis: Long) : Problem
    data class NoChapters(val title: String, override val millis: Long) : Problem
    data class Failed(val message: String, override val millis: Long) : Problem
    data class TimedOut(val step: Step, override val millis: Long) : Problem

    enum class Step { FIRST_PAGE, CHAPTERS }
}

class SourceCheckRunner(
    private val stepTimeoutMs: Long = 60_000L,
    private val concurrency: Int = 3,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    suspend fun check(probe: SourceProbe): SourceCheckStatus {
        val start = clock()
        fun elapsed() = clock() - start
        var step = SourceCheckStatus.Step.FIRST_PAGE
        return try {
            val novels = withTimeout(stepTimeoutMs) { probe.firstPage() }
            val first = novels.firstOrNull() ?: return SourceCheckStatus.NoNovels(elapsed())
            step = SourceCheckStatus.Step.CHAPTERS
            val chapters = withTimeout(stepTimeoutMs) { probe.chapters(first) }
            if (chapters.isEmpty()) {
                SourceCheckStatus.NoChapters(first.title, elapsed())
            } else {
                SourceCheckStatus.Ok(novels.size, chapters.size, elapsed())
            }
        } catch (e: TimeoutCancellationException) {
            SourceCheckStatus.TimedOut(step, elapsed())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = e.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            SourceCheckStatus.Failed(message ?: e::class.simpleName ?: "Error", elapsed())
        }
    }

    /** Checks every probe, [concurrency] at a time, reporting each status change through [onStatus]. */
    suspend fun <K> runAll(probes: List<Pair<K, SourceProbe>>, onStatus: (K, SourceCheckStatus) -> Unit) {
        val permits = Semaphore(concurrency)
        coroutineScope {
            for ((key, probe) in probes) {
                launch {
                    permits.withPermit {
                        onStatus(key, SourceCheckStatus.Checking)
                        onStatus(key, check(probe))
                    }
                }
            }
        }
    }

    companion object {
        /** Problems first once the run has ended; the given order otherwise and among equals. */
        fun <T> orderForDisplay(items: List<T>, finished: Boolean, status: (T) -> SourceCheckStatus): List<T> =
            if (finished) items.sortedBy { if (status(it) is SourceCheckStatus.Problem) 0 else 1 } else items
    }
}
