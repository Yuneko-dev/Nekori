package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.download.service.NovelDownloadPreferences.Companion.SourceOverride

@Inject
@ContributesIntoSet(AppScope::class)
class NovelRateLimitPreferencesMigration(
    private val preferenceStore: PreferenceStore,
    private val novelDownloadPreferences: NovelDownloadPreferences,
) : Migration {
    override val version: Float = 22f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        val oldEnabled = preferenceStore.getBoolean("novel_download_throttling_enabled", true)
        if (oldEnabled.isSet()) {
            novelDownloadPreferences.enableRequestThrottling().set(oldEnabled.get())
        }

        val oldDelay = preferenceStore.getInt("novel_download_delay_ms", 3000)
        if (oldDelay.isSet()) {
            novelDownloadPreferences.requestDelay().set(oldDelay.get())
        }

        val oldJitter = preferenceStore.getInt("novel_download_random_delay_ms", 1000)
        if (oldJitter.isSet()) {
            novelDownloadPreferences.requestJitter().set(oldJitter.get())
        }

        val oldOverridesJson = preferenceStore.getString("novel_source_overrides", "{}")
        if (oldOverridesJson.isSet() && oldOverridesJson.get().let { it.isNotEmpty() && it != "{}" }) {
            val rawJson = oldOverridesJson.get()
            val rootObject = runCatching { Json.parseToJsonElement(rawJson).jsonObject }.getOrNull()

            if (rootObject == null) {
                logcat(LogPriority.ERROR) {
                    "NovelRateLimitPreferencesMigration: novel_source_overrides isn't valid JSON, " +
                        "skipping override migration entirely"
                }
            } else {
                rootObject.forEach { (sourceIdKey, element) ->
                    val legacy = runCatching { Json.decodeFromJsonElement<LegacySourceOverride>(element) }
                        .onFailure {
                            logcat(LogPriority.ERROR) {
                                "NovelRateLimitPreferencesMigration: skipping unparsable override " +
                                    "for source $sourceIdKey: ${it.message}"
                            }
                        }
                        .getOrNull() ?: return@forEach

                    novelDownloadPreferences.setSourceOverride(
                        SourceOverride(
                            sourceId = legacy.sourceId,
                            delayMillis = legacy.downloadDelay,
                            jitterMillis = legacy.randomDelayRange,
                            permits = null,
                            enabled = legacy.enabled,
                        ),
                    )
                }
            }
        }

        return true
    }

    @Serializable
    private data class LegacySourceOverride(
        val sourceId: Long,
        val downloadDelay: Int? = null,
        val randomDelayRange: Int? = null,
        val updateDelay: Int? = null,
        val massImportDelay: Int? = null,
        val enabled: Boolean = true,
    )
}
