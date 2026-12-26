package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.inputFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PluginSettingsResetTest {
    private fun settings() = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"group","label":"Nested","children":[
            {"type":"text","key":"visible","label":"Visible","defaultValue":"default"}]}],
            "values":{"visible":"custom"}}""",
        PluginInputSchemaKind.SETTING,
    )

    private class Fixture(initial: CanonicalPluginInputs) {
        val source = mockk<JsSource>(relaxed = true)
        var stored = initial
        var read: suspend () -> CanonicalPluginInputs = { stored }
        var reset: suspend () -> Unit = { }
        val model: PluginSettingsViewModel

        init {
            val sessions = mockk<PluginWorkflowSessions>()
            val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
            every { lease.source } returns source
            every { lease.sessionId } returns "real-workflow"
            every { source.contextStamp("real-workflow") } returns 1L
            coEvery { sessions.acquire(source, "parent") } returns lease
            coEvery { source.readInputs(PluginInputSchemaKind.SETTING, "real-workflow") } coAnswers { read() }
            coEvery { source.resetSettings("real-workflow") } coAnswers { reset() }
            model = PluginSettingsViewModel(source, "parent", sessions)
        }

        suspend fun awaitState(predicate: (PluginSettingsViewModel.State) -> Boolean) =
            withContext(Dispatchers.Default) { withTimeout(5_000) { model.state.first { predicate(it) } } }

        suspend fun ready() = awaitState { it.canEdit }

        fun verifyCalls(resets: Int, reads: Int) {
            coVerify(exactly = resets) { source.resetSettings("real-workflow") }
            coVerify(exactly = resets) { source.resetSettings(any()) }
            coVerify(exactly = reads) { source.readInputs(PluginInputSchemaKind.SETTING, "real-workflow") }
            coVerify(exactly = 0) { source.setSetting(any(), any(), any()) }
        }
    }

    private fun checkReset(initial: CanonicalPluginInputs = settings(), block: suspend Fixture.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val fixture = Fixture(initial)
        try {
            fixture.ready()
            fixture.block()
        } finally {
            fixture.model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `reset dispatches once and blocks overlapping edits reloads and resets`() = checkReset {
        val gate = CompletableDeferred<Unit>()
        reset = {
            gate.await()
            stored = stored.copy(values = stored.values.put("visible", PluginInputValue.StringValue("fresh")))
        }
        val field = stored.definitions.inputFields().first()
        model.edit(field)
        assertFalse(model.state.value.canReset)
        model.reset()
        verifyCalls(0, 1)
        model.dismiss()
        assertTrue(model.state.value.canReset)
        model.reset()
        assertTrue(model.state.value.resetting)
        assertFalse(model.state.value.canChoose)
        assertFalse(model.state.value.canReset)
        model.reset()
        model.reload()
        model.edit(field)
        model.commitChoice(field, PluginInputValue.StringValue("late"))
        assertNull(model.state.value.draft)
        gate.complete(Unit)
        ready()
        verifyCalls(1, 2)
        assertEquals(stored, model.state.value.inputs)
        assertFalse(model.state.value.resetFailed)
    }

    @Test
    fun `reset dispatches even when every saved override is hidden`() = checkReset(
        CanonicalPluginMapper.decodeInputs("""{"definitions":[],"values":{}}""", PluginInputSchemaKind.SETTING),
    ) {
        assertTrue(model.state.value.canReset)
        model.reset()
        ready()
        verifyCalls(1, 2)
    }

    @Test
    fun `failed reset is retried explicitly without reading unacknowledged values`() = checkReset {
        reset = { error("Rejected") }
        model.reset()
        ready()
        assertTrue(model.state.value.resetFailed)
        assertTrue(model.state.value.canReset)
        verifyCalls(1, 1)
        reset = { }
        model.reset()
        ready()
        assertFalse(model.state.value.resetFailed)
        verifyCalls(2, 2)
    }

    @Test
    fun `acknowledged reset refresh failure retries only the read`() = checkReset {
        val before = model.state.value.inputs
        read = { error("Refresh unavailable") }
        model.reset()
        awaitState { it.savedRefreshFailed && !it.resetting }
        assertFalse(model.state.value.canReset)
        assertFalse(model.state.value.resetFailed)
        assertEquals(before, model.state.value.inputs)
        model.reset()
        verifyCalls(1, 2)
        read = { stored }
        model.reload()
        ready()
        assertFalse(model.state.value.savedRefreshFailed)
        assertEquals(stored, model.state.value.inputs)
        verifyCalls(1, 3)
    }
}
