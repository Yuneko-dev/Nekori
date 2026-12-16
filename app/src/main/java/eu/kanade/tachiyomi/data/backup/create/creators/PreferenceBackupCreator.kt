package eu.kanade.tachiyomi.data.backup.create.creators

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.jsplugin.source.JsPluginSettingsBackup
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.awaitInitialized
import eu.kanade.tachiyomi.source.preferenceKey
import eu.kanade.tachiyomi.source.sourcePreferences
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences

class PreferenceBackupCreator internal constructor(
    private val sourceManager: SourceManager,
    private val preferenceStore: PreferenceStore,
    private val sourcePreferenceValues: (JsSource) -> Map<String, *> = { _ -> emptyMap<String, Any?>() },
) {

    @Inject
    constructor(
        context: Context,
        sourceManager: SourceManager,
        preferenceStore: PreferenceStore,
    ) : this(
        sourceManager = sourceManager,
        preferenceStore = preferenceStore,
        sourcePreferenceValues = { source: JsSource -> source.sourcePreferences(context).all },
    )

    fun createApp(includePrivatePreferences: Boolean): List<BackupPreference> {
        return preferenceStore.getAll()
            .filterKeys { it != "extension_repos" && it != "disabled_extension_repos" && it != "ext_updates_count" }
            .toBackupPreferences()
            .withPrivatePreferences(includePrivatePreferences)
            .filter { includePrivatePreferences || !TranslationPreferences.isSecretKey(it.key) }
    }

    suspend fun createSource(includePrivatePreferences: Boolean): List<BackupSourcePreferences> {
        check(sourceManager.awaitInitialized()) { "Plugin source settings are not available yet" }
        return sourceManager.getAll()
            .filterIsInstance<JsSource>()
            .map {
                val hostPreferences = sourcePreferenceValues(it).toBackupPreferences()
                    .filterNot { preference -> preference.key == JsPluginSettingsBackup.BACKUP_KEY }
                    .withPrivatePreferences(includePrivatePreferences)
                val packet = it.exportPluginSettings(includePrivatePreferences)
                BackupSourcePreferences(
                    it.preferenceKey(),
                    hostPreferences + BackupPreference(
                        JsPluginSettingsBackup.BACKUP_KEY,
                        StringPreferenceValue(packet),
                    ),
                )
            }
            .filter { it.prefs.isNotEmpty() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, *>.toBackupPreferences(): List<BackupPreference> {
        return this
            .filterKeys { !Preference.isAppState(it) }
            .mapNotNull { (key, value) ->
                when (value) {
                    is Int -> BackupPreference(key, IntPreferenceValue(value))
                    is Long -> BackupPreference(key, LongPreferenceValue(value))
                    is Float -> BackupPreference(key, FloatPreferenceValue(value))
                    is String -> BackupPreference(key, StringPreferenceValue(value))
                    is Boolean -> BackupPreference(key, BooleanPreferenceValue(value))
                    is Set<*> -> (value as? Set<String>)?.let {
                        BackupPreference(key, StringSetPreferenceValue(it))
                    }
                    else -> null
                }
            }
    }

    private fun List<BackupPreference>.withPrivatePreferences(include: Boolean) =
        if (include) {
            this
        } else {
            this.filter { !Preference.isPrivate(it.key) }
        }
}
