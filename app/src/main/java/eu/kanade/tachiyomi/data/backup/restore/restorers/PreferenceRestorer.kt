package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import android.util.Log
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.library.LibraryUpdateJob
import eu.kanade.tachiyomi.jsplugin.source.JsPluginSettingsBackup
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.awaitInitialized
import eu.kanade.tachiyomi.source.preferenceKey
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.ui.reader.setting.NovelContentPreferences
import kotlinx.coroutines.CancellationException
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.ContentPreferencesLock
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.plusAssign
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences

class PreferenceRestorer internal constructor(
    private val context: Context,
    private val getCategories: GetCategories,
    private val preferenceStore: PreferenceStore,
    private val sourceManager: () -> SourceManager = { error("SourceManager not provided") },
    private val sourcePreferenceStore: (String) -> PreferenceStore = { key: String ->
        AndroidPreferenceStore(context, sourcePreferences(context, key))
    },
) {
    @Inject
    constructor(
        context: Context,
        getCategories: GetCategories,
        preferenceStore: PreferenceStore,
        sourceManager: Lazy<SourceManager>,
    ) : this(
        context = context,
        getCategories = getCategories,
        preferenceStore = preferenceStore,
        sourceManager = sourceManager::value,
        sourcePreferenceStore = { key: String -> AndroidPreferenceStore(context, sourcePreferences(context, key)) },
    )
    suspend fun restoreApp(
        preferences: List<BackupPreference>,
        backupCategories: List<BackupCategory>?,
    ): List<String> {
        val failures = restorePreferences(
            preferences,
            preferenceStore,
            backupCategories,
        )

        LibraryUpdateJob.setupTask(context)
        BackupCreateJob.setupTask(context)
        return failures
    }

    suspend fun restoreSource(preferences: List<BackupSourcePreferences>): List<String> {
        val hasPluginPackets = preferences.any { source ->
            source.prefs.any { it.key == JsPluginSettingsBackup.BACKUP_KEY }
        }
        val sources = if (hasPluginPackets) {
            val manager = sourceManager()
            if (manager.awaitInitialized()) manager.getAll().filterIsInstance<JsSource>() else emptyList()
        } else {
            emptyList()
        }
        return preferences.flatMap {
            val sourcePrefs = sourcePreferenceStore(it.sourceKey)
            val failures = restorePreferences(
                it.prefs.filterNot { preference ->
                    preference.key == JsPluginSettingsBackup.BACKUP_KEY || Preference.isAppState(preference.key)
                },
                sourcePrefs,
                isAppPreferences = false,
            ).toMutableList()
            val packets = it.prefs.filter { preference -> preference.key == JsPluginSettingsBackup.BACKUP_KEY }
            if (packets.isNotEmpty()) {
                try {
                    val packet = (packets.single().value as? StringPreferenceValue)?.value
                        ?: error("Invalid plugin settings backup packet")
                    check(JsPluginSettingsBackup.retainPending(sourcePrefs, packet)) {
                        "An unresolved plugin settings restore already exists"
                    }
                    val source = sources.firstOrNull { source -> source.preferenceKey() == it.sourceKey }
                    checkNotNull(source) { "Plugin settings restore is pending source availability" }
                    source.restorePluginSettings(packet)
                    JsPluginSettingsBackup.clearAcknowledged(sourcePrefs, packet)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failures += JsPluginSettingsBackup.BACKUP_KEY
                    Log.e("PreferenceRestorer", "Could not apply plugin settings backup; packet retained when possible")
                }
            }
            failures
        }
    }

    internal suspend fun restorePreferences(
        toRestore: List<BackupPreference>,
        preferenceStore: PreferenceStore,
        backupCategories: List<BackupCategory>? = null,
        isAppPreferences: Boolean = true,
    ): List<String> {
        val originalContent = synchronized(ContentPreferencesLock) {
            preferenceStore.getAll().filterKeys { it in NovelContentPreferences.collectionKeys }
        }
        // Validate all present content values before the first preference write.
        val contentValues = toRestore.filter { it.key in NovelContentPreferences.collectionKeys }.associate {
            it.key to runCatching {
                val raw = (it.value as? StringPreferenceValue)?.value
                    ?: error("Content collection must be a string")
                NovelContentPreferences.validatedRestoreValue(it.key, raw)
            }
        }
        val failures = mutableListOf<String>()
        val allCategories = if (backupCategories != null) getCategories.await() else emptyList()
        val categoriesByName = allCategories.associateBy { it.name }
        val backupCategoriesById = backupCategories?.associateBy { it.id.toString() }.orEmpty()
        val prefs = preferenceStore.getAll()
        toRestore.forEach { (key, value) ->
            try {
                contentValues[key]?.let { candidate ->
                    synchronized(ContentPreferencesLock) {
                        check(preferenceStore.getAll()[key] == originalContent[key])
                        preferenceStore.getString(key).set(candidate.getOrThrow())
                    }
                    return@forEach
                }
                when (value) {
                    is IntPreferenceValue -> {
                        if (prefs[key] is Int?) {
                            val newValue = if (key == LibraryPreferences.DEFAULT_CATEGORY_PREF_KEY) {
                                backupCategoriesById[value.value.toString()]
                                    ?.let { categoriesByName[it.name]?.id?.toInt() }
                            } else {
                                value.value
                            }

                            newValue?.let { preferenceStore.getInt(key).set(it) }
                        }
                    }
                    is LongPreferenceValue -> {
                        if (prefs[key] is Long?) {
                            preferenceStore.getLong(key).set(value.value)
                        }
                    }
                    is FloatPreferenceValue -> {
                        if (prefs[key] is Float?) {
                            preferenceStore.getFloat(key).set(value.value)
                        }
                    }
                    is StringPreferenceValue -> {
                        val keepsSavedSecret = isAppPreferences && TranslationPreferences.isSecretKey(key) &&
                            value.value.isBlank() && !(prefs[key] as? String).isNullOrBlank()
                        if (prefs[key] is String? && !keepsSavedSecret) {
                            preferenceStore.getString(key).set(value.value)
                        }
                    }
                    is BooleanPreferenceValue -> {
                        if (prefs[key] is Boolean?) {
                            preferenceStore.getBoolean(key).set(value.value)
                        }
                    }
                    is StringSetPreferenceValue -> {
                        if (prefs[key] is Set<*>?) {
                            val restored = restoreCategoriesPreference(
                                key,
                                value.value,
                                preferenceStore,
                                backupCategoriesById,
                                categoriesByName,
                            )
                            if (!restored) preferenceStore.getStringSet(key).set(value.value)
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failures += key
                // Parser exceptions may contain the user's JSON; report only the preference key.
                Log.e("PreferenceRestorer", "Failed to restore preference <$key>")
            }
        }
        return failures
    }

    private fun restoreCategoriesPreference(
        key: String,
        value: Set<String>,
        preferenceStore: PreferenceStore,
        backupCategoriesById: Map<String, BackupCategory>,
        categoriesByName: Map<String, Category>,
    ): Boolean {
        val categoryPreferences =
            LibraryPreferences.categoryPreferenceKeys + NovelDownloadPreferences.categoryPreferenceKeys
        if (key !in categoryPreferences) return false

        val ids = value.mapNotNull {
            backupCategoriesById[it]?.name?.let { name ->
                categoriesByName[name]?.id?.toString()
            }
        }

        if (ids.isNotEmpty()) {
            preferenceStore.getStringSet(key) += ids
        }
        return true
    }
}
