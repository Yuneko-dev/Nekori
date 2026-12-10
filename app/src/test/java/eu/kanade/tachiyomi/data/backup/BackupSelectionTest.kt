package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BackupSelectionTest {

    private val noSections = BackupOptions(
        libraryEntries = false,
        categories = false,
        appSettings = false,
        extensionRepositories = false,
        sourceSettings = false,
    )

    @Test
    fun `chapter details and private consent cannot create a backup without a data section`() {
        assertFalse(noSections.copy(privateSettings = true).canCreate())
        listOf(
            noSections.copy(libraryEntries = true),
            noSections.copy(categories = true),
            noSections.copy(appSettings = true),
            noSections.copy(extensionRepositories = true),
            noSections.copy(sourceSettings = true),
        ).forEach { assertTrue(it.canCreate()) }
    }

    @Test
    fun `private consent is available only when backing up app or source settings`() {
        val consent = BackupOptions.settingsOptions.single { it.getter(noSections.copy(privateSettings = true)) }
        for (app in listOf(false, true)) {
            for (source in listOf(false, true)) {
                val options = noSections.copy(appSettings = app, sourceSettings = source)
                assertEquals(app || source, consent.enabled(options))
                assertEquals(options.copy(privateSettings = true), consent.setter(options, true))
            }
        }
    }

    @Test
    fun `restore requires a selected section even when legacy type flags are set`() {
        val flags = booleanArrayOf(false, false, false, false, false, true, true)
        assertFalse(RestoreOptions.fromBooleanArray(flags).canRestore())
        for (section in 0..4) {
            val selected = flags.copyOf().apply { this[section] = true }
            assertTrue(RestoreOptions.fromBooleanArray(selected).canRestore())
        }
    }
}
