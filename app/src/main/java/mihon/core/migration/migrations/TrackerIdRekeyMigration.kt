package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext

@Inject
@ContributesIntoSet(AppScope::class)
class TrackerIdRekeyMigration(
    private val preferenceStore: PreferenceStore,
) : Migration {
    override val version: Float = 23f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean = withIOContext {
        val idRemaps = listOf(
            10L to 100L, // NovelUpdates
            11L to 101L, // NovelList
            12L to 102L, // RanobeDb
            13L to 11L, // MangaBaka
            14L to 10L, // Hikka
        )

        for ((oldId, newId) in idRemaps) {
            moveStringPreference(preferenceStore, "pref_mangasync_username_$oldId", "pref_mangasync_username_$newId")
            moveStringPreference(
                preferenceStore,
                "pref_mangasync_displayname_$oldId",
                "pref_mangasync_displayname_$newId",
            )
            moveStringPreference(preferenceStore, "pref_mangasync_password_$oldId", "pref_mangasync_password_$newId")
            moveStringPreference(preferenceStore, "track_token_$oldId", "track_token_$newId")
            moveBooleanPreference(
                preferenceStore,
                "pref_tracker_auth_expired_$oldId",
                "pref_tracker_auth_expired_$newId",
            )
        }

        return@withIOContext true
    }

    private fun moveStringPreference(preferenceStore: PreferenceStore, oldKey: String, newKey: String) {
        val old = preferenceStore.getString(Preference.privateKey(oldKey), "")
        if (!old.isSet()) return
        preferenceStore.getString(Preference.privateKey(newKey), "").set(old.get())
        old.delete()
    }

    private fun moveBooleanPreference(preferenceStore: PreferenceStore, oldKey: String, newKey: String) {
        val old = preferenceStore.getBoolean(Preference.privateKey(oldKey), false)
        if (!old.isSet()) return
        preferenceStore.getBoolean(Preference.privateKey(newKey), false).set(old.get())
        old.delete()
    }
}
