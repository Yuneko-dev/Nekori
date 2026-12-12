package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeoutException

class JsSourceBrowseParsingTest {

    @Test
    fun `canonical pages retain raw path bytes and require explicit pagination`() {
        val result = JsSource.parseBrowseResponse(
            """{"items":[{"title":"Novel","path":" //raw//path/#chapter/ ","cover":"cover.jpg"}],"hasNextPage":false}""",
        )
        assertEquals(listOf(JsSource.ParsedBrowseNovel("Novel", " //raw//path/#chapter/ ", "cover.jpg")), result.novels)
        assertEquals(false, result.hasNextPage)
        assertEquals(
            emptyList<JsSource.ParsedBrowseNovel>(),
            JsSource.parseBrowseResponse("""{"items":[],"hasNextPage":true}""").novels,
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "null", " ", "{}", "17", "[]",
            "{\"novels\":[],\"hasNextPage\":false}",
            "{\"items\":[]}",
            "{\"items\":[],\"hasNextPage\":null}",
            "{\"items\":[],\"hasNextPage\":\"true\"}",
            "{\"items\":[],\"hasNextPage\":1}",
            "{\"items\":[{}],\"hasNextPage\":false}",
            "{\"items\":[{\"title\":\"Novel\",\"path\":4}],\"hasNextPage\":false}",
            "{\"items\":[{\"title\":\" \",\"path\":\"/novel\"}],\"hasNextPage\":false}",
            "{\"items\":[null],\"hasNextPage\":false}",
            "{\"items\":[{\"title\":\"Novel\",\"path\":\" \"}],\"hasNextPage\":false}",
        ],
    )
    fun `legacy and malformed pages are rejected at the native boundary`(response: String) {
        assertThrows(IllegalArgumentException::class.java) { JsSource.parseBrowseResponse(response) }
    }

    @Test
    fun `malformed JSON is not converted to an empty result`() {
        assertThrows(IllegalArgumentException::class.java) {
            JsSource.parseBrowseResponse("{\"items\":[{\"title\":\"private-payload\"")
        }
    }

    @Test
    fun `JSON encoded strings are not decoded a second time as plugin pages`() {
        val quoted = JsonPrimitive("""{"items":[],"hasNextPage":false}""").toString()
        assertThrows(IllegalArgumentException::class.java) { JsSource.parseBrowseResponse(quoted) }
    }

    @Test
    fun `browse timeout becomes ordinary failure but caller cancellation propagates`() {
        assertThrows(TimeoutException::class.java) {
            runBlocking {
                JsSource.callBrowseWithTimeout(timeoutMillis = 25) {
                    delay(200)
                    "[]"
                }
            }
        }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                JsSource.callBrowseWithTimeout(timeoutMillis = 1_000) {
                    throw CancellationException("caller cancelled")
                }
            }
        }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withTimeout(25) {
                    JsSource.callBrowseWithTimeout(timeoutMillis = 1_000) {
                        delay(200)
                        "[]"
                    }
                }
            }
        }
    }

    @Test
    fun `a nested deadline is not mistaken for the browse adapter's own timeout`() {
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking {
                JsSource.callBrowseWithTimeout(timeoutMillis = 1_000) {
                    withTimeout(25) {
                        delay(200)
                        "[]"
                    }
                }
            }
        }
    }
}
