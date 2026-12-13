package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.download.service.RateLimitCandidate
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager

/**
 * Sources come from JavaScript plugins here, so registration lags process start by seconds. Callers
 * that run in that window must be able to tell "not ready yet" from "not installed".
 */
class SourceResolutionTest {

    private class FakeSourceManager : SourceManager {
        private val _isInitialized = MutableStateFlow(false)
        override val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

        override val isUiReady = MutableStateFlow(false)

        fun markInitialized() {
            isUiReady.value = true
            _isInitialized.value = true
        }

        override val sources = MutableStateFlow<List<Source>>(emptyList())
        override fun get(sourceKey: Long): Source? = sources.value.find { it.id == sourceKey }
        override fun getOrStub(sourceKey: Long): Source = throw UnsupportedOperationException()
        override fun getAll(): List<Source> = sources.value
        override fun getOnlineSources(): List<HttpSource> = emptyList()
        override fun getRateLimitCandidates(): List<RateLimitCandidate> = emptyList()
        override fun getStubSources(): List<StubSource> = emptyList()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cached JS warning stays hidden during incomplete discovery and pending plugin startup`() = runTest {
        val manager = FakeSourceManager()
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { manager.observeMissingSource(42).toList(warnings) }
        runCurrent()

        manager.isUiReady.value = true // Cached details may open with a partial list.
        manager.sources.value = listOf(mockk<Source> { every { id } returns 17 })
        runCurrent()
        assertEquals(listOf(false), warnings.distinct())

        val registered = mockk<JsSource> { every { id } returns 42 }
        manager.sources.value = listOf(registered) // Registered but no live reader session yet.
        runCurrent()
        manager.markInitialized()
        runCurrent()
        assertEquals(listOf(false), warnings.distinct())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `complete registry never flashes missing when the list collector lags behind the live map`() = runTest {
        val registry = FakeSourceManager()
        val deliverList = CompletableDeferred<Unit>()
        val manager = object : SourceManager by registry {
            override val sources = registry.sources.onEach { if (it.isNotEmpty()) deliverList.await() }
        }
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { manager.observeMissingSource(42).toList(warnings) }
        runCurrent()

        registry.sources.value = listOf(mockk<JsSource> { every { id } returns 42 })
        runCurrent()
        registry.markInitialized() // Current get(42) succeeds; the observer still has the previous, empty list.
        runCurrent()
        assertEquals(listOf(false), warnings.distinct())

        deliverList.complete(Unit)
        runCurrent()
        assertEquals(listOf(false), warnings.distinct())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `same open screen follows confirmed missing uninstall and reinstall by source ID`() = runTest {
        val manager = FakeSourceManager()
        manager.markInitialized()
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { manager.observeMissingSource(42).toList(warnings) }

        fun assertMissing(expected: Boolean) {
            runCurrent()
            assertEquals(expected, warnings.last())
        }

        assertMissing(true)
        val other = mockk<Source> { every { id } returns 17 }
        manager.sources.value = listOf(other)
        assertMissing(true)
        manager.sources.value = listOf(other, mockk<JsSource> { every { id } returns 42 })
        assertMissing(false)
        manager.sources.value = listOf(other)
        assertMissing(true)
        manager.sources.value = listOf(mockk<JsSource> { every { id } returns 42 })
        assertMissing(false)
    }

    @Test
    fun `awaitInitialized returns true once registration completes`() = runTest {
        val sourceManager = FakeSourceManager()
        launch {
            delay(1_000)
            sourceManager.markInitialized()
        }

        assertTrue(sourceManager.awaitInitialized(timeoutMillis = 30_000))
    }

    @Test
    fun `partial registration releases readers but not destructive jobs`() = runTest {
        val sourceManager = FakeSourceManager()
        launch {
            delay(100)
            sourceManager.isUiReady.value = true
        }

        assertTrue(sourceManager.awaitUiReady(timeoutMillis = 500))
        assertFalse(sourceManager.awaitInitialized(timeoutMillis = 500))
    }

    @Test
    fun `awaitInitialized reports failure instead of hanging when registration never completes`() = runTest {
        assertFalse(FakeSourceManager().awaitInitialized(timeoutMillis = 30_000))
    }
}
