package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
            val value = PluginInputValue.StringValue(" secret /# ")
            model.change(value)
            model.save()
            assertTrue(model.state.value.saving)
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
