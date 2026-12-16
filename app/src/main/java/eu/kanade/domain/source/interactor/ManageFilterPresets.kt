package eu.kanade.domain.source.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.model.FilterPresetList
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import logcat.LogPriority
import logcat.logcat

@Inject
class ManageFilterPresets(
    private val preferences: SourcePreferences,
) {
    fun getPresets(sourceId: Long): FilterPresetList {
        val presets = preferences.filterPresets(sourceId).get()
        val queries = preferences.filterPresetQueries(sourceId).get()
        return FilterPresetList(presets.presets.map { it.copy(searchQuery = queries[it.id]) })
    }

    fun getPresetsFlow(sourceId: Long): Flow<List<FilterPreset>> = combine(
        preferences.filterPresets(sourceId).changes(),
        preferences.filterPresetQueries(sourceId).changes(),
    ) { presets, queries ->
        presets.presets.map { it.copy(searchQuery = queries[it.id]) }
    }

    fun savePreset(
        sourceId: Long,
        name: String,
        filters: FilterList,
        setAsDefault: Boolean = false,
        searchQuery: String? = null,
        favorite: Boolean = true,
    ): Result<Unit> = runCatching { serializeFilters(filters) }.fold(
        onSuccess = { savePresetState(sourceId, name, it, setAsDefault, searchQuery, favorite) },
        onFailure = { Result.failure(it) },
    )

    /** Canonical JS forms keep their own versioned snapshot in the same existing preference String. */
    fun savePresetState(
        sourceId: Long,
        name: String,
        filterState: String,
        setAsDefault: Boolean = false,
        searchQuery: String? = null,
        favorite: Boolean = true,
    ): Result<Unit> {
        return runCatching {
            val currentPresets = preferences.filterPresets(sourceId).get()

            val newPreset = FilterPreset(
                id = maxOf(System.currentTimeMillis(), (currentPresets.presets.maxOfOrNull { it.id } ?: 0L) + 1),
                sourceId = sourceId,
                name = name,
                filterState = filterState,
                isDefault = setAsDefault,
                isFavorite = favorite,
            )

            val updatedPresets = if (setAsDefault) {
                currentPresets.presets.map { it.copy(isDefault = false) } + newPreset
            } else {
                currentPresets.presets + newPreset
            }

            val query = searchQuery.takeIf { !setAsDefault }
            if (query != null) {
                val queries = preferences.filterPresetQueries(sourceId)
                queries.set(queries.get() + (newPreset.id to query))
            }

            preferences.filterPresets(sourceId).set(
                FilterPresetList(updatedPresets),
            )
            logcat(LogPriority.INFO) { "FilterPresets: Saved preset '$name' for sourceId=$sourceId" }
        }.onFailure { error ->
            logcat(LogPriority.ERROR) { "FilterPresets: Failed to save preset: ${error.message}" }
        }
    }

    /** A preset with the same name, or with the same filters and search text. */
    fun findDuplicate(sourceId: Long, name: String, filters: FilterList, searchQuery: String?): FilterPreset? =
        findDuplicateState(sourceId, name, serializeFilters(filters), searchQuery)

    /** A preset with the same name, or with the same canonical filter state and search text. */
    fun findDuplicateState(sourceId: Long, name: String, filterState: String, searchQuery: String?): FilterPreset? {
        val presets = getPresets(sourceId).presets
        presets.find { it.name.trim().equals(name.trim(), ignoreCase = true) }?.let { return it }
        return presets.find { it.filterState == filterState && it.searchQuery == searchQuery }
    }

    fun getPreset(sourceId: Long, presetId: Long): FilterPreset? =
        getPresets(sourceId).presets.find { it.id == presetId }

    fun deletePreset(sourceId: Long, presetId: Long) {
        val currentPresets = preferences.filterPresets(sourceId).get()
        val presetToDelete = currentPresets.presets.find { it.id == presetId }
        val updatedPresets = currentPresets.presets.filter { it.id != presetId }
        preferences.filterPresets(sourceId).set(
            FilterPresetList(updatedPresets),
        )
        val queries = preferences.filterPresetQueries(sourceId)
        val storedQueries = queries.get()
        if (presetId in storedQueries) queries.set(storedQueries - presetId)
        logcat(LogPriority.INFO) { "FilterPresets: Deleted preset ${presetToDelete?.name ?: presetId}" }
    }

    fun setDefaultPreset(sourceId: Long, presetId: Long?) {
        if (presetId != null && getPreset(sourceId, presetId)?.searchQuery != null) return
        val currentPresets = preferences.filterPresets(sourceId).get()
        val updatedPresets = currentPresets.presets.map { preset ->
            preset.copy(isDefault = preset.id == presetId)
        }
        preferences.filterPresets(sourceId).set(
            FilterPresetList(updatedPresets),
        )
        val defaultName = updatedPresets.find { it.isDefault }?.name
        logcat(LogPriority.INFO) { "FilterPresets: Set default preset to: $defaultName" }
    }

    fun getDefaultPresetState(sourceId: Long): String? {
        val preset = preferences.filterPresets(sourceId).get().presets.find { it.isDefault }
        return preset?.filterState
    }

    fun setFavorite(sourceId: Long, presetId: Long, favorite: Boolean) {
        val currentPresets = preferences.filterPresets(sourceId).get()
        preferences.filterPresets(sourceId).set(
            FilterPresetList(
                currentPresets.presets.map { if (it.id == presetId) it.copy(isFavorite = favorite) else it },
            ),
        )
    }

    fun movePreset(sourceId: Long, presetId: Long, toIndex: Int) {
        val presets = preferences.filterPresets(sourceId).get().presets.toMutableList()
        val fromIndex = presets.indexOfFirst { it.id == presetId }
        if (fromIndex < 0) return
        presets.add(toIndex.coerceIn(0, presets.lastIndex), presets.removeAt(fromIndex))
        preferences.filterPresets(sourceId).set(FilterPresetList(presets))
    }

    companion object {
        fun serializeFilters(filters: FilterList): String = FilterPresetState.serialize(filters)

        fun applyPresetState(filters: FilterList, presetState: String) = FilterPresetState.restore(filters, presetState)
    }
}
