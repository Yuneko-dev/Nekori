package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeoutException

class JsSourceBrowseParsingTest {

    @Test
    fun `accepts LNReader arrays and host envelopes while retaining raw paths`() {
        val result = JsSource.parseBrowseResponse(
            """
                [
                  {"name":"Novel","path":"//raw/path/#chapter/","cover":"cover.jpg"},
                  {"name":12,"path":"/bad"},
                  {"name":"No path"}
                ]
            """.trimIndent(),
        )

        assertEquals(
            listOf(JsSource.ParsedBrowseNovel("Novel", "//raw/path/#chapter/", "cover.jpg", null)),
            result.novels,
        )
        assertNull(result.hasNextPage)

        val envelope = JsSource.parseBrowseResponse("""{"novels":[],"hasNextPage":false}""")
        assertEquals(emptyList<JsSource.ParsedBrowseNovel>(), envelope.novels)
        assertEquals(false, envelope.hasNextPage)

        val legacyEnvelope = JsSource.parseBrowseResponse("""{"results":[],"hasNextPage":"true"}""")
        assertEquals(true, legacyEnvelope.hasNextPage)
    }

    @Test
    fun `valid empty arrays differ from malformed and all-invalid results`() {
        assertEquals(emptyList<JsSource.ParsedBrowseNovel>(), JsSource.parseBrowseResponse("[]").novels)

        listOf(
            "null",
            " ",
            "{}",
            "17",
            "[{}]",
            "[{\"name\":\"Novel\",\"path\":4}]",
            "[{\"name\":\" \",\"path\":\"/novel\"}]",
        ).forEach { malformed ->
            assertThrows(IllegalArgumentException::class.java) {
                JsSource.parseBrowseResponse(malformed)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{\"novels\":null}",
            "{\"novels\":{}}",
            "{\"results\":17}",
            "{\"novels\":{\"results\":[]}}",
            "{\"novels\":[],\"hasNextPage\":[]}",
            "{\"novels\":[],\"hasNextPage\":1}",
            "{\"results\":[],\"hasNextPage\":\"not-a-boolean\"}",
            "[null,17,[],{},true]",
            "[{\"name\":\"Novel\",\"path\":false}]",
            "[{\"name\":null,\"path\":\"/novel\"}]",
            "[{\"name\":\"Novel\",\"path\":\" \"}]",
        ],
    )
    fun `wrong list pagination and required field shapes are not valid empty pages`(response: String) {
        assertThrows(IllegalArgumentException::class.java) {
            JsSource.parseBrowseResponse(response)
        }
    }

    @Test
    fun `optional malformed metadata does not discard valid rows or change their path bytes`() {
        val response = JsSource.parseBrowseResponse(
            """
                {"results":[
                  null, 17, [], {},
                  {"name":"Novel","path":" //raw//path/#chapter/ ","cover":{},"author":[]},
                  {"name":"Other","path":"https://example.invalid//novel/#tail/","cover":null,"author":false}
                ],"hasNextPage":null}
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                JsSource.ParsedBrowseNovel("Novel", " //raw//path/#chapter/ ", null, null),
                JsSource.ParsedBrowseNovel("Other", "https://example.invalid//novel/#tail/", null, null),
            ),
            response.novels,
        )
        assertNull(response.hasNextPage)
    }

    @Test
    fun `malformed JSON is not converted to an empty result`() {
        assertThrows(IllegalArgumentException::class.java) {
            JsSource.parseBrowseResponse("{\"novels\":[{\"name\":\"private-payload\"")
        }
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
