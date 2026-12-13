package eu.kanade.tachiyomi.jsplugin.source

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/** Canonical backup packets are opaque here; only the shared API validates or applies their values. */
internal object JsPluginSettingsBackup {
    const val BACKUP_KEY = "nekori_v3_settings_snapshot"
    val pendingKey: String = Preference.appStateKey("nekori_v3_settings_pending")

    private val lock = Any()

    fun pending(store: PreferenceStore): String? = synchronized(lock) {
        val value = store.getAll()[pendingKey] ?: return@synchronized null
        check(value is String) { "Invalid pending plugin settings packet" }
        value
    }

    /** Never replace a different unresolved packet merely because its plugin/runtime is unavailable. */
    fun retainPending(store: PreferenceStore, packet: String): Boolean = synchronized(lock) {
        val existing = store.getAll()[pendingKey]
        if (existing != null && existing != packet) return@synchronized false
        store.getString(pendingKey).set(packet)
        true
    }

    /** An old acknowledgement cannot erase a packet replaced while its application was suspended. */
    fun clearAcknowledged(store: PreferenceStore, packet: String): Boolean = synchronized(lock) {
        if (store.getAll()[pendingKey] != packet) return@synchronized false
        store.getString(pendingKey).delete()
        true
    }
}
