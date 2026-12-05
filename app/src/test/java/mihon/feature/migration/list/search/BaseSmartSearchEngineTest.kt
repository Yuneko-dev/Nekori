package mihon.feature.migration.list.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.Collections
import java.util.concurrent.TimeoutException

class BaseSmartSearchEngineTest {

    @ParameterizedTest
    @ValueSource(strings = ["the great novel", "great novel", "great", "the great", "the"])
    fun `deep search retains any successful variant`(successfulQuery: String) = runBlocking {
        val result = TestEngine().deepSearchResult { query ->
            if (query == successfulQuery) listOf("The Great Novel") else error("variant failed")
        }

        assertEquals("The Great Novel", result)
    }

    @Test
    fun `all ordinary failures return no candidate`() = runBlocking {
        assertNull(TestEngine().deepSearchResult { error("variant failed") })
        assertNull(TestEngine().regularSearchResult { error("search failed") })
    }

    @Test
    fun `ordinary RPC timeouts only discard the failed variant`() = runBlocking {
        val result = TestEngine().deepSearchResult { query ->
            if (query == "the") listOf("The Great Novel") else throw TimeoutException("variant timed out")
        }

        assertEquals("The Great Novel", result)
        assertNull(TestEngine().regularSearchResult { throw TimeoutException("search timed out") })
    }

    @Test
    fun `variant isolation preserves extra parameters query generation and best-match scoring`() = runBlocking {
        val queries = Collections.synchronizedSet(mutableSetOf<String>())
        val result = TestEngine(extraSearchParams = "extra:novel").deepSearchResult { query ->
            queries += query
            when (query) {
                "great extra:novel" -> listOf("A Great Novel")
                "the extra:novel" -> listOf("The Great Novel")
                else -> error("variant failed")
            }
        }

        assertEquals("The Great Novel", result)
        assertEquals(
            setOf("the great novel", "great novel", "great", "the great", "the")
                .map { "$it extra:novel" }.toSet(),
            queries,
        )
    }

    @Test
    fun `deep search still applies the eligible threshold after sibling failures`() = runBlocking {
        assertNull(
            TestEngine(eligibleThreshold = 0.9).deepSearchResult { query ->
                if (query == "the") listOf("A Great Novel") else error("variant failed")
            },
        )
        // Preserve the existing regular-search single-result shortcut rather than changing its scoring policy.
        assertEquals("Unrelated", TestEngine().regularSearchResult { listOf("Unrelated") })
    }

    @Test
    fun `search cancellation is not converted into a missing candidate`() {
        assertThrows<CancellationException> {
            runBlocking {
                TestEngine().deepSearchResult { throw CancellationException("cancel search") }
            }
        }
    }

    @Test
    fun `cancelling the parent cancels every active search variant`() = runBlocking {
        withTimeout(5_000) {
            val started = List(5) { CompletableDeferred<Unit>() }
            val cancelled = List(5) { CompletableDeferred<Unit>() }
            val queryOrder = listOf("the great novel", "great novel", "great", "the great", "the")
            val search = async {
                TestEngine().deepSearchResult { query ->
                    val index = queryOrder.indexOf(query)
                    started[index].complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                        emptyList()
                    } finally {
                        cancelled[index].complete(Unit)
                    }
                }
            }
            started.forEach { it.await() }
            search.cancel()
            assertThrows<CancellationException> { search.await() }
            cancelled.forEach { it.await() }
        }
    }

    private class TestEngine(
        extraSearchParams: String? = null,
        eligibleThreshold: Double = BaseSmartSearchEngine.MIN_ELIGIBLE_THRESHOLD,
    ) : BaseSmartSearchEngine<String>(extraSearchParams, eligibleThreshold) {
        override fun getTitle(result: String): String = result

        suspend fun deepSearchResult(searchAction: SearchAction<String>): String? =
            deepSearch(searchAction, "The Great Novel")

        suspend fun regularSearchResult(searchAction: SearchAction<String>): String? =
            regularSearch(searchAction, "The Great Novel")
    }
}
