package eu.kanade.tachiyomi.ui.browse.source.check

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.source.interactor.GetEnabledNovelSources
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.source.service.SourceManager

/**
 * Checks the novel sources shown in Browse > Sources. Only network calls are made: nothing found
 * is written to the library or the database.
 */
@Inject
@ViewModelKey(SourceCheckViewModel::class)
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class SourceCheckViewModel(
    private val getEnabledNovelSources: GetEnabledNovelSources,
    private val sourceManager: SourceManager,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State())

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
            state.update { current ->
                current.copy(loading = false, entries = found.map { Entry(it.id, it.name, it.lang) })
            }
        }
    }

    fun start() {
        if (run?.isActive == true) return
        state.update { current ->
            current.copy(
                running = true,
                finished = false,
                entries = current.entries.map { it.copy(status = SourceCheckStatus.Waiting) },
            )
        }
        run = viewModelScope.launch {
            try {
                val probes = state.value.entries.mapNotNull { entry ->
                    sources[entry.sourceId]?.let { entry.sourceId to probeOf(it) }
                }
                SourceCheckRunner().runAll(probes) { id, status -> setStatus(id, status) }
            } finally {
                state.update { current ->
                    current.copy(
                        running = false,
                        finished = true,
                        entries = current.entries.map {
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
        state.update { current ->
            current.copy(
                entries = current.entries.map { if (it.sourceId == sourceId) it.copy(status = status) else it },
            )
        }
    }

    private fun probeOf(source: CatalogueSource) = object : SourceProbe {
        override suspend fun firstPage(): List<SManga> = withIOContext { source.getPopularManga(1).mangas }
        override suspend fun chapters(manga: SManga): List<SChapter> = withIOContext { source.getChapterList(manga) }
    }
}
