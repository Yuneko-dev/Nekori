package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.util.Log
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.jsplugin.source.JsPluginSettingsBackup
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.service.SourceManager

class JsPluginSettingsRestoreTest {
    private val store = InMemoryPreferenceStore()
    private val source = mockk<JsSource> { every { id } returns 7L }
    private val manager = mockk<SourceManager> {
        every { isInitialized } returns MutableStateFlow(true)
        every { getAll() } returns listOf(source)
    }
    private val restorer = PreferenceRestorer(
        context = mockk(),
        getCategories = mockk(),
        preferenceStore = InMemoryPreferenceStore(),
        sourceManager = { manager },
        sourcePreferenceStore = { store },
    )

    private suspend fun assertPendingRestore(packet: String) {
        mockkStatic(Log::class)
        try {
            every { Log.e("PreferenceRestorer", any()) } returns 0
            restorer.restoreSource(backup(packet)) shouldBe listOf(JsPluginSettingsBackup.BACKUP_KEY)
        } finally {
            unmockkStatic(Log::class)
        }
    }

    private fun backup(packet: String) = listOf(
        BackupSourcePreferences(
            sourceKey = "source_7",
            prefs = listOf(BackupPreference(JsPluginSettingsBackup.BACKUP_KEY, StringPreferenceValue(packet))),
        ),
    )

    @Test
    fun `canonical packet is applied through the source rather than written as a preference`() = runTest {
        val packet = "opaque packet validated by the shared API"
        coEvery { source.restorePluginSettings(packet) } returns Unit

        restorer.restoreSource(backup(packet)) shouldBe emptyList<String>()

        coVerify(exactly = 1) { source.restorePluginSettings(packet) }
        store.getAll().containsKey(JsPluginSettingsBackup.BACKUP_KEY) shouldBe false
        JsPluginSettingsBackup.pending(store) shouldBe null
    }

    @Test
    fun `acknowledgement of an old packet preserves a concurrent newer replacement`() = runTest {
        coEvery { source.restorePluginSettings("old") } answers {
            store.getString(JsPluginSettingsBackup.pendingKey).set("new")
        }

        restorer.restoreSource(backup("old")) shouldBe emptyList<String>()

        JsPluginSettingsBackup.pending(store) shouldBe "new"
    }

    @Test
    fun `a different unresolved packet is not replaced or sent to the source`() = runTest {
        JsPluginSettingsBackup.retainPending(store, "pending") shouldBe true

        assertPendingRestore("incoming")

        JsPluginSettingsBackup.pending(store) shouldBe "pending"
        coVerify(exactly = 0) { source.restorePluginSettings(any()) }
    }

    @Test
    fun `an absent plugin retains its opaque packet and reports pending restore`() = runTest {
        every { manager.getAll() } returns emptyList()

        assertPendingRestore("packet")

        JsPluginSettingsBackup.pending(store) shouldBe "packet"
    }

    @Test
    fun `failed package validation retains pending data without changing ordinary source settings`() = runTest {
        store.getString("mirror").set("local")
        coEvery { source.restorePluginSettings(any()) } throws IllegalArgumentException("safe validation error")

        assertPendingRestore("invalid")

        JsPluginSettingsBackup.pending(store) shouldBe "invalid"
        store.getString("mirror").get() shouldBe "local"
    }

    @Test
    fun `cancellation propagates while preserving the unacknowledged packet`() = runTest {
        coEvery { source.restorePluginSettings(any()) } throws CancellationException("cancelled")

        assertThrows<CancellationException> { restorer.restoreSource(backup("packet")) }

        JsPluginSettingsBackup.pending(store) shouldBe "packet"
    }

    @Test
    fun `ordinary source preferences do not start or wait for plugin runtime resolution`() = runTest {
        val ordinaryRestorer = PreferenceRestorer(
            context = mockk(),
            getCategories = mockk(),
            preferenceStore = InMemoryPreferenceStore(),
            sourceManager = { error("Ordinary source restore must not resolve the runtime") },
            sourcePreferenceStore = { store },
        )

        ordinaryRestorer.restoreSource(
            listOf(
                BackupSourcePreferences(
                    "source_7",
                    listOf(BackupPreference("mirror", StringPreferenceValue("saved"))),
                ),
            ),
        ) shouldBe emptyList<String>()

        store.getString("mirror").get() shouldBe "saved"
    }
}
