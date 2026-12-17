package eu.kanade.tachiyomi.ui.browse.source.check

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.interactor.GetEnabledNovelSources
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.core.viewmodel.StateViewModel
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Checks the novel sources shown in Browse > Sources. Only network calls are made: nothing found
 * is written to the library or the database.
 */
class SourceCheckViewModel(
    private val getEnabledNovelSources: GetEnabledNovelSources = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
) : StateViewModel<SourceCheckViewModel.State>(State()) {

    data class Entry(
        val sourceId: Long,
        val name: String,
        val lang: String,
        val status: SourceCheckStatus = SourceCheckStatus.Waiting,
    )

    data class State(
        val loading: Boolean = true,
        val entries: List<Entry> = emptyList(),
        val running: Boolean = false,
        val finished: Boolean = false,
    ) {
        val shown: List<Entry> get() = SourceCheckRunner.orderForDisplay(entries, finished) { it.status }
        val okCount: Int get() = entries.count { it.status is SourceCheckStatus.Ok }
        val problemCount: Int get() = entries.count { it.status is SourceCheckStatus.Problem }
    }

    private var sources: Map<Long, CatalogueSource> = emptyMap()
    private var run: Job? = null

    init {
        viewModelScope.launch {
            val found = sourcesToCheck(getEnabledNovelSources.subscribe().first())
                .mapNotNull { sourceManager.get(it.id) as? CatalogueSource }
            sources = found.associateBy { it.id }
            mutableState.update { state ->
                state.copy(loading = false, entries = found.map { Entry(it.id, it.name, it.lang) })
            }
        }
    }

    fun start() {
        if (run?.isActive == true) return
        mutableState.update { state ->
            state.copy(
                running = true,
                finished = false,
                entries = state.entries.map { it.copy(status = SourceCheckStatus.Waiting) },
            )
        }
        run = viewModelScope.launch {
            try {
                val probes = state.value.entries.mapNotNull { entry ->
                    sources[entry.sourceId]?.let { entry.sourceId to probeOf(it) }
                }
                SourceCheckRunner().runAll(probes) { id, status -> setStatus(id, status) }
            } finally {
                mutableState.update { state ->
                    state.copy(
                        running = false,
                        finished = true,
                        entries = state.entries.map {
                            if (it.status == SourceCheckStatus.Waiting || it.status == SourceCheckStatus.Checking) {
                                it.copy(status = SourceCheckStatus.NotChecked)
                            } else {
                                it
                            }
                        },
                    )
                }
            }
        }
    }

    fun stop() {
        run?.cancel()
    }

    private fun setStatus(sourceId: Long, status: SourceCheckStatus) {
        mutableState.update { state ->
            state.copy(
                entries = state.entries.map { if (it.sourceId == sourceId) it.copy(status = status) else it },
            )
        }
    }

    private fun probeOf(source: CatalogueSource) = object : SourceProbe {
        override suspend fun firstPage(): List<SManga> = withIOContext { source.getPopularManga(1).mangas }
        override suspend fun chapters(manga: SManga): List<SChapter> = withIOContext { source.getChapterList(manga) }
    }
}
