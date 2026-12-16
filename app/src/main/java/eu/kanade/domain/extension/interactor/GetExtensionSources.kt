package eu.kanade.domain.extension.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Inject
class GetExtensionSources(
    private val preferences: SourcePreferences,
) {

    fun subscribe(sources: List<Source>): Flow<List<ExtensionSourceItem>> {
        val labelAsName = sources.map { it.name }.distinct().size > 1
        return preferences.disabledSources.changes().map { disabledSources ->
            sources.map { source ->
                ExtensionSourceItem(
                    source = source,
                    enabled = source.id.toString() !in disabledSources,
                    labelAsName = labelAsName,
                )
            }
        }
    }
}

data class ExtensionSourceItem(
    val source: Source,
    val enabled: Boolean,
    val labelAsName: Boolean,
)
