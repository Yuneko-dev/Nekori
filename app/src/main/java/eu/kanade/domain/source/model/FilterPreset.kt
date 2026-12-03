package eu.kanade.domain.source.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class FilterPreset(
    val id: Long,
    val sourceId: Long,
    val name: String,
    val filterState: String, // JSON-encoded filter state
    val isDefault: Boolean = false,
    @Transient val searchQuery: String? = null,
)

@Serializable
data class FilterPresetList(
    val presets: List<FilterPreset> = emptyList(),
)
