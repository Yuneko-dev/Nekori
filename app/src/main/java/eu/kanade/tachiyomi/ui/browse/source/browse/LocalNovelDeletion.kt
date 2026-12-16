package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import logcat.LogPriority
import logcat.logcat
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.source.local.LocalNovelEntryRef
import tachiyomi.source.local.LocalNovelListedManga
import tachiyomi.source.local.LocalNovelSource
import java.util.IdentityHashMap
import kotlin.coroutines.cancellation.CancellationException

data class LocalNovelDeleteTarget(val manga: Manga, val entry: LocalNovelEntryRef)

data class LocalNovelDeleteResult(val deleted: Int = 0, val failed: Int = 0, val cleanupFailed: Int = 0)

class LocalNovelDeleteSelection internal constructor(
    internal val snapshot: LocalNovelBrowseSnapshot,
    val targets: List<LocalNovelDeleteTarget>,
)

/** One local paging generation only. No listing history, filesystem handles or persisted metadata. */
internal class LocalNovelBrowseSnapshot(page: MangasPage, mangas: List<Manga>) {
    private var current = true
    private val entries = IdentityHashMap<Manga, LocalNovelEntryRef>()
    private val rows = mutableMapOf<Long, Pair<StateFlow<Manga>, LocalNovelEntryRef>>()

    init {
        val listed = page.mangas.groupBy { it.url }
        mangas.filter { it.source == LocalNovelSource.ID }.forEach { manga ->
            val entry = (listed[manga.url]?.singleOrNull() as? LocalNovelListedManga)?.entry
            if (entry != null && entry.name == manga.url) entries[manga] = entry
        }
    }

    @Synchronized
    fun invalidate() {
        current = false
        entries.clear()
        rows.clear()
    }

    @Synchronized
    fun isCurrent(): Boolean = current

    @Synchronized
    fun bind(manga: Manga, flow: StateFlow<Manga>) {
        if (!current || manga.source != LocalNovelSource.ID) return
        val entry = entries[manga] ?: return
        rows[manga.id] = flow to entry
    }

    @Synchronized
    fun target(manga: Manga): LocalNovelDeleteTarget? {
        if (!current) return null
        val (flow, entry) = rows[manga.id] ?: return null
        // Local row flows own fresh model instances, so a still-rendered row from an older generation fails closed.
        return LocalNovelDeleteTarget(manga, entry).takeIf { flow.value === manga && entry.name == manga.url }
    }
}

internal class LocalNovelDeletion(
    private val source: LocalNovelSource,
    private val updateManga: UpdateManga,
    private val getLibraryManga: GetLibraryManga,
    private val coverCache: CoverCache,
) {
    suspend fun delete(
        targets: List<LocalNovelDeleteTarget>,
        isCurrent: () -> Boolean,
    ): LocalNovelDeleteResult {
        val caller = currentCoroutineContext()
        var result = LocalNovelDeleteResult()
        for (target in targets) {
            caller.ensureActive()
            val outcome = withNonCancellableContext {
                if (!isCurrent()) return@withNonCancellableContext Outcome.DELETE_FAILED
                val removed = try {
                    source.deleteNovelEntry(target.entry)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    logcat(LogPriority.WARN) { "Local novel deletion: filesystem operation failed" }
                    false
                }
                if (!removed) return@withNonCancellableContext Outcome.DELETE_FAILED

                val updated = try {
                    updateManga.await(
                        MangaUpdate(target.manga.id) {
                            favoriteAt = null
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!updated) {
                    logcat(LogPriority.WARN) { "Local novel deletion: file removed, database cleanup failed" }
                    return@withNonCancellableContext Outcome.CLEANUP_FAILED
                }
                try {
                    getLibraryManga.removeFromLibrary(target.manga.id)
                    target.manga.removeCovers(coverCache)
                    Outcome.DELETED
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    logcat(LogPriority.WARN) { "Local novel deletion: file removed, cache cleanup failed" }
                    Outcome.CLEANUP_FAILED
                }
            }
            // The current item finishes its cleanup attempt, but caller cancellation never becomes an item failure.
            caller.ensureActive()
            result = when (outcome) {
                Outcome.DELETED -> result.copy(deleted = result.deleted + 1)
                Outcome.DELETE_FAILED -> result.copy(failed = result.failed + 1)
                Outcome.CLEANUP_FAILED -> result.copy(cleanupFailed = result.cleanupFailed + 1)
            }
        }
        caller.ensureActive()
        return result
    }

    private enum class Outcome { DELETED, DELETE_FAILED, CLEANUP_FAILED }
}
