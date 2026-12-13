package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.inputFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class PluginSettingsViewModelTest {
    private val inputs = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"password","key":"raw.key/#","label":"Password","defaultValue":"","persistence":"session"}],"values":{"raw.key/#":""}}""",
        PluginInputSchemaKind.SETTING,
    )

    @Test
    fun `empty password looks unset and nonempty passwords share a fixed mask`() {
        val password = inputs.definitions.inputFields().single()
        assertNull(password.settingSummary(PluginInputValue.StringValue("")))
        val mask = password.settingSummary(PluginInputValue.StringValue("a"))
        assertFalse(mask.isNullOrBlank())
        assertEquals(mask, password.settingSummary(PluginInputValue.StringValue("not the same length")))
    }

    // The real IO dispatcher must be allowed to return before virtual time elapses.
    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(5_000) { block() }
    }

    @Test
    fun `failed Save retains exact draft and sends explicit workflow token`() =
        assertFailedSave(IllegalArgumentException("private authored error"))

    @Test
    fun `timed out Save retains the draft for retry`() = assertFailedSave(TimeoutException("Plugin call timed out"))

    @Test
    fun `cancelled plugin Save clears progress and retains the draft for retry`() =
        assertFailedSave(CancellationException("Plugin activation"))

    private fun assertFailedSave(failure: Exception) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val source = mockk<JsSource>(relaxed = true)
        val sessions = mockk<PluginWorkflowSessions>()
        val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
        every { lease.sessionId } returns "workflow"
        every { lease.source } returns source
        every { source.contextStamp("workflow") } returns 1L
        coEvery { sessions.acquire(source, "parent") } returns lease
        val loaded = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        coEvery { source.readInputs(PluginInputSchemaKind.SETTING, "workflow") } coAnswers {
            loaded.await()
            inputs
        }
        coEvery { source.getCurrentBaseUrl() } returns "https://effective.invalid/"
        coEvery { source.setSetting(any(), any(), "workflow") } coAnswers {
            saved.await()
            throw failure
        }
        val model = PluginSettingsViewModel(source, "parent", sessions)
        try {
            assertTrue(model.state.value.loading)
            assertFalse(model.state.value.loadError)
            loaded.complete(Unit)
            awaitIo { model.state.first { !it.loading } }
            model.edit(inputs.definitions.inputFields().single())
            model.save() // Opening an editor and keeping the original value must not fire SettingChange.
            coVerify(exactly = 0) { source.setSetting(any(), any(), any()) }
            val value = PluginInputValue.StringValue(" secret /# ")
            model.change(value)
            model.valid(false)
            model.save()
            assertFalse(model.state.value.saving)
            coVerify(exactly = 0) { source.setSetting(any(), any(), any()) }

            model.valid(true)
            model.save()
            assertTrue(model.state.value.saving)
            model.change(PluginInputValue.StringValue("late input"))
            model.valid(false)
            model.dismiss()
            assertTrue(model.state.value.draft?.valid == true)
            assertEquals(value, model.state.value.draft?.value)
            assertFalse(model.state.value.loading)
            saved.complete(Unit)
            awaitIo { model.state.first { it.draft?.error == true } }
            val state = model.state.value
            assertFalse(state.saving)
            assertEquals(value, state.draft?.value)
            assertTrue(state.draft?.error == true)
            assertEquals(inputs.values, state.inputs!!.values)
            coVerify(exactly = 1) { source.setSetting("raw.key/#", value, "workflow") }
        } finally {
            loaded.complete(Unit)
            saved.complete(Unit)
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `switch waits for acknowledgement without a draft and retries only on a new tap`() = runTest {
        val settings = CanonicalPluginMapper.decodeInputs(
            """{"definitions":[{"type":"switch","key":"comments","label":"Comments","defaultValue":false}],
                "values":{"comments":false}}""",
            PluginInputSchemaKind.SETTING,
        )
        val field = settings.definitions.inputFields().single()
        val enabled = PluginInputValue.BooleanValue(true)
        val disabled = PluginInputValue.BooleanValue(false)
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val source = mockk<JsSource>(relaxed = true)
        val sessions = mockk<PluginWorkflowSessions>()
        val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
        every { lease.sessionId } returns "workflow"
        every { lease.source } returns source
        coEvery { sessions.acquire(source, "parent") } returns lease
        var reads = 0
        coEvery { source.readInputs(PluginInputSchemaKind.SETTING, "workflow") } coAnswers {
            when (++reads) {
                1 -> settings
                2 -> error("Refresh failed")
                else -> inputs
            }
        }
        val rejected = CompletableDeferred<Unit>()
        coEvery { source.setSetting(any(), any(), "workflow") } coAnswers {
            rejected.await()
            error("Rejected")
        }
        val model = PluginSettingsViewModel(source, "parent", sessions)
        try {
            awaitIo { model.state.first { it.canEdit } }
            model.commitChoice(field, disabled)
            model.commitChoice(field, enabled)
            model.commitChoice(field, enabled)
            assertTrue(model.state.value.saving)
            assertTrue(model.state.value.canChoose)
            assertEquals(enabled, model.state.value.displayed(field))
            assertNull(model.state.value.draft)
            assertEquals(disabled, model.state.value.inputs!!.values[field.key])
            rejected.complete(Unit)
            awaitIo { model.state.first { it.choiceErrorKey == field.key } }
            assertEquals(disabled, model.state.value.displayed(field))
            assertNull(model.state.value.draft)
            assertEquals(disabled, model.state.value.inputs!!.values[field.key])
            coVerify(exactly = 1) { source.setSetting(any(), any(), "workflow") }

            coEvery { source.setSetting(any(), any(), "workflow") } returns Unit
            model.commitChoice(field, enabled)
            awaitIo { model.state.first { it.savedRefreshFailed } }
            assertNull(model.state.value.choiceErrorKey)
            assertEquals(enabled, model.state.value.inputs!!.values[field.key])
            model.commitChoice(field, disabled)
            model.edit(field)
            assertNull(model.state.value.draft)
            model.reload()
            awaitIo { model.state.first { it.canEdit } }
            assertEquals(inputs, model.state.value.inputs)
            model.commitChoice(field, disabled)
            coVerify(exactly = 2) { source.setSetting(field.key, enabled, "workflow") }
            coVerify(exactly = 2) { source.setSetting(any(), any(), any()) }
        } finally {
            rejected.complete(Unit)
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `fast checkbox taps keep their last selection during a successful write`() = assertRapidCheckboxChoices(false)

    @Test
    fun `a rejected checkbox write does not roll back a newer selection`() = assertRapidCheckboxChoices(true)

    private fun assertRapidCheckboxChoices(rejectFirst: Boolean) = runTest {
        val settings = CanonicalPluginMapper.decodeInputs(
            """{"definitions":[{"type":"checkbox","key":"layouts","label":"Layouts","defaultValue":[],
                "options":[{"value":"a","label":"A"},{"value":"b","label":"B"}]}],"values":{"layouts":[]}}""",
            PluginInputSchemaKind.SETTING,
        )
        val field = settings.definitions.inputFields().single()
        val first = PluginInputValue.StringList(persistentListOf("a"))
        val last = PluginInputValue.StringList(persistentListOf("b"))
        var stored = settings.values.getValue(field.key)
        val gate = CompletableDeferred<Unit>()
        val writes = mutableListOf<PluginInputValue>()
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val source = mockk<JsSource>(relaxed = true)
        val sessions = mockk<PluginWorkflowSessions>()
        val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
        every { lease.sessionId } returns "workflow"
        every { lease.source } returns source
        coEvery { sessions.acquire(source, null) } returns lease
        coEvery { source.readInputs(PluginInputSchemaKind.SETTING, "workflow") } coAnswers {
            settings.copy(values = settings.values.put(field.key, stored))
        }
        coEvery { source.setSetting(field.key, any(), "workflow") } coAnswers {
            val picked = secondArg<PluginInputValue>()
            writes.add(picked)
            if (writes.size == 1) {
                gate.await()
                if (rejectFirst) error("First choice rejected")
            }
            stored = picked
        }
        val model = PluginSettingsViewModel(source, null, sessions)
        try {
            awaitIo { model.state.first { it.canEdit } }
            model.commitChoice(field, first)
            assertTrue(model.state.value.canChoose)
            model.commitChoice(field, PluginInputValue.StringList(persistentListOf("a", "b")))
            model.commitChoice(field, last)
            assertEquals(last, model.state.value.displayed(field))
            assertEquals(listOf(first), writes)
            gate.complete(Unit)
            val final = awaitIo {
                model.state.first {
                    it.canEdit && it.choices.isEmpty() &&
                        it.inputs?.values?.get(field.key) == last
                }
            }
            assertEquals(last, final.displayed(field))
            assertNull(final.choiceErrorKey)
            assertEquals(listOf(first, last), writes)
        } finally {
            gate.complete(Unit)
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `acknowledged Save plus refresh failure never resubmits the write on Retry`() =
        assertRefreshFailed(IllegalStateException("refresh failed"))

    @Test
    fun `cancelled refresh after a successful Save clears progress without resending the write`() =
        assertRefreshFailed(CancellationException("Plugin activation"))

    private fun assertRefreshFailed(failure: Exception) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val source = mockk<JsSource>(relaxed = true)
        val sessions = mockk<PluginWorkflowSessions>()
        val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
        every { lease.sessionId } returns "workflow"
        every { lease.source } returns source
        every { source.contextStamp("workflow") } returns 1L
        coEvery { sessions.acquire(source, null) } returns lease
        var reads = 0
        coEvery { source.readInputs(PluginInputSchemaKind.SETTING, "workflow") } coAnswers {
            if (++reads == 2) throw failure
            inputs.copy(
                values = inputs.values.put(
                    "raw.key/#",
                    PluginInputValue.StringValue(
                        if (reads >
                            2
                        ) {
                            "new"
                        } else {
                            ""
                        },
                    ),
                ),
            )
        }
        coEvery { source.getCurrentBaseUrl() } returns "https://effective.invalid/"
        coEvery { source.setSetting(any(), any(), "workflow") } returns Unit
        val model = PluginSettingsViewModel(source, null, sessions)
        try {
            awaitIo { model.state.first { !it.loading } }
            model.edit(inputs.definitions.inputFields().single())
            model.change(PluginInputValue.StringValue("new"))
            model.save()
            awaitIo { model.state.first { it.savedRefreshFailed } }
            assertTrue(model.state.value.savedRefreshFailed)
            assertFalse(model.state.value.loading || model.state.value.saving || model.state.value.loadError)
            assertNull(model.state.value.draft)
            assertEquals(PluginInputValue.StringValue("new"), model.state.value.inputs!!.values["raw.key/#"])
            model.reload()
            awaitIo { model.state.first { !it.loading && !it.savedRefreshFailed } }
            assertFalse(model.state.value.savedRefreshFailed)
            assertNotNull(model.state.value.inputs)
            coVerify(exactly = 1) { source.setSetting("raw.key/#", PluginInputValue.StringValue("new"), "workflow") }
            coVerify(exactly = 3) { source.readInputs(PluginInputSchemaKind.SETTING, "workflow") }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
