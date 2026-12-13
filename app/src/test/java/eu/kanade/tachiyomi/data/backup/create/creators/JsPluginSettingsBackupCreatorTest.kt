package eu.kanade.tachiyomi.data.backup.create.creators

import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.jsplugin.source.JsPluginSettingsBackup
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.source.service.SourceManager

class JsPluginSettingsBackupCreatorTest {
    private val source = mockk<JsSource> { every { id } returns 7L }
    private val manager = mockk<SourceManager> {
        every { isInitialized } returns MutableStateFlow(true)
        every { getAll() } returns listOf(source)
    }
    private val hostValues = mapOf(
        "mirror" to "host value",
        Preference.privateKey("host_secret") to "private host value",
        JsPluginSettingsBackup.pendingKey to "unvalidated secret packet",
        JsPluginSettingsBackup.BACKUP_KEY to "stale wire packet",
    )
    private val creator = PreferenceBackupCreator(manager, InMemoryPreferenceStore()) { hostValues }

    @Test
    fun `ordinary source backup uses filtered canonical export and excludes raw pending packets`() = runTest {
        coEvery { source.exportPluginSettings(false) } returns "filtered canonical packet"

        val backup = creator.createSource(includePrivatePreferences = false).single()

        backup.sourceKey shouldBe "source_7"
        backup.prefs shouldBe listOf(
            BackupPreference("mirror", StringPreferenceValue("host value")),
            BackupPreference(JsPluginSettingsBackup.BACKUP_KEY, StringPreferenceValue("filtered canonical packet")),
        )
        coVerify(exactly = 1) { source.exportPluginSettings(false) }
    }

    @Test
    fun `sensitive consent is forwarded to canonical export but does not include pending app state`() = runTest {
        coEvery { source.exportPluginSettings(true) } returns "sensitive canonical packet"

        val preferences = creator.createSource(includePrivatePreferences = true).single().prefs

        preferences.any { it.key == Preference.privateKey("host_secret") } shouldBe true
        preferences.any { it.key == JsPluginSettingsBackup.pendingKey } shouldBe false
        preferences.single { it.key == JsPluginSettingsBackup.BACKUP_KEY }.value shouldBe
            StringPreferenceValue("sensitive canonical packet")
        coVerify(exactly = 1) { source.exportPluginSettings(true) }
    }

    @Test
    fun `failed export does not silently produce a source backup missing plugin settings`() = runTest {
        coEvery { source.exportPluginSettings(false) } throws IllegalStateException("unavailable")

        assertThrows<IllegalStateException> { creator.createSource(includePrivatePreferences = false) }
    }

    @Test
    fun `cancelled export is not swallowed as an empty source settings snapshot`() = runTest {
        coEvery { source.exportPluginSettings(false) } throws CancellationException("cancelled")

        assertThrows<CancellationException> { creator.createSource(includePrivatePreferences = false) }
    }
}
