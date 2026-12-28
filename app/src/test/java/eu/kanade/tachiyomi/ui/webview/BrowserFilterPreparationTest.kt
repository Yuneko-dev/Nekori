package eu.kanade.tachiyomi.ui.webview

import androidx.lifecycle.viewModelScope
import eu.kanade.presentation.webview.BrowserAdBlock
import eu.kanade.presentation.webview.BrowserWindow
import eu.kanade.tachiyomi.network.NetworkPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserFilterPreparationTest {
    @Test
    fun `failed cold attempt does not retry for stale submissions after turning off`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val model = WebViewViewModel(
            BrowserLaunch(null, null, null),
            mockk(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            NetworkPreferences(InMemoryPreferenceStore()),
            this,
        )
        mockkObject(BrowserAdBlock)
        try {
            val attempt = CompletableDeferred<Unit>()
            coEvery { BrowserAdBlock.prepare(any(), any(), any()) } coAnswers { attempt.await() }
            val tab = requireNotNull(model.current)
            val target = mockk<BrowserWindow>(relaxUnitFun = true)
            tab.windows.add(target)

            model.changeAdBlock(true)
            model.navigate(tab, "https://old.test/")
            model.navigate(tab, "https://latest.test/")
            model.navigate(tab, "https://latest.test/")
            model.changeAdBlock(false)
            verify(exactly = 1) { target.load("https://latest.test/") }

            attempt.completeExceptionally(IOException("offline"))
            runCurrent()
            coVerify(exactly = 1) { BrowserAdBlock.prepare(any(), any(), any()) }
            verify(exactly = 1) { target.load(any()) }
        } finally {
            model.viewModelScope.cancel()
            unmockkObject(BrowserAdBlock)
            Dispatchers.resetMain()
        }
    }
}
