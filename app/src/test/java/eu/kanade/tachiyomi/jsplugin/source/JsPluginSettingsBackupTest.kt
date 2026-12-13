package eu.kanade.tachiyomi.jsplugin.source

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference

class JsPluginSettingsBackupTest {
    private val store = InMemoryPreferenceStore()

    @Test
    fun `pending packets are app state and cannot leak through ordinary preference backup`() {
        Preference.isAppState(JsPluginSettingsBackup.pendingKey) shouldBe true
        Preference.isAppState(JsPluginSettingsBackup.BACKUP_KEY) shouldBe false
    }

    @Test
    fun `a different unresolved packet is preserved rather than overwritten`() {
        JsPluginSettingsBackup.retainPending(store, "first opaque packet") shouldBe true
        JsPluginSettingsBackup.retainPending(store, "second opaque packet") shouldBe false
        JsPluginSettingsBackup.pending(store) shouldBe "first opaque packet"
    }

    @Test
    fun `retaining the same pending packet is idempotent`() {
        JsPluginSettingsBackup.retainPending(store, "packet") shouldBe true
        JsPluginSettingsBackup.retainPending(store, "packet") shouldBe true
        JsPluginSettingsBackup.clearAcknowledged(store, "packet") shouldBe true
        JsPluginSettingsBackup.pending(store) shouldBe null
    }

    @Test
    fun `an acknowledgement never clears a newer pending replacement`() {
        JsPluginSettingsBackup.retainPending(store, "old") shouldBe true
        store.getString(JsPluginSettingsBackup.pendingKey).set("new")

        JsPluginSettingsBackup.clearAcknowledged(store, "old") shouldBe false
        JsPluginSettingsBackup.pending(store) shouldBe "new"
        JsPluginSettingsBackup.clearAcknowledged(store, "new") shouldBe true
    }
}
