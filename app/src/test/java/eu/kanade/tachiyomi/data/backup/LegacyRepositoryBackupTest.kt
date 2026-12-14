package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class LegacyRepositoryBackupTest {
    @Test
    fun `old APK URLs and update count do not propagate through app backups`() {
        val store = InMemoryPreferenceStore()
        store.getStringSet("extension_repos", emptySet()).set(setOf("https://old.invalid"))
        store.getStringSet("disabled_extension_repos", emptySet()).set(setOf("https://disabled.invalid"))
        store.getInt("ext_updates_count", 0).set(3)
        store.getString("js_plugin_repositories_backup").set("[]")
        val creator = PreferenceBackupCreator(mockk(), store)
        for (includePrivate in listOf(false, true)) {
            assertEquals(listOf("js_plugin_repositories_backup"), creator.createApp(includePrivate).map { it.key })
        }
    }
}
