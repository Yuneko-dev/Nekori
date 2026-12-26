package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@OptIn(ExperimentalCoroutinesApi::class)
class DownloaderRateLimitErrorTest {

    @Test
    fun `recognizes rate limited plugin and HTTP 429 errors`() {
        assertTrue(
            Downloader.isRateLimitedNovelDownloadError(
                JsRuntimeException(
                    message = "Slow down",
                    jsStack = "",
                    pluginErrorCode = "Too many requests (429). Please try again later.",
                ),
            ),
        )
        assertTrue(
            Downloader.isRateLimitedNovelDownloadError(
                JsRuntimeException(message = "Retry later", jsStack = "", httpStatus = 429),
            ),
        )
        assertTrue(
            Downloader.isRateLimitedNovelDownloadError(
                JsRuntimeException(message = "Request failed with status 429", jsStack = ""),
            ),
        )
        assertTrue(
            Downloader.isRateLimitedNovelDownloadError(
                RuntimeException("wrapped", HttpException(429)),
            ),
        )
    }

    @Test
    fun `does not classify other errors as rate limited`() {
        assertFalse(
            Downloader.isRateLimitedNovelDownloadError(
                JsRuntimeException(
                    message = "Captcha error, please open in webview",
                    jsStack = "",
                    pluginErrorCode = "Captcha error, please open in webview",
                    httpStatus = 403,
                ),
            ),
        )
        assertFalse(Downloader.isRateLimitedNovelDownloadError(HttpException(503)))
        assertFalse(Downloader.isRateLimitedNovelDownloadError(IllegalStateException("Chapter is empty")))
    }

    @Test
    fun `retries chapter text once after 3500 milliseconds`() = runTest {
        var attempts = 0
        val result = Downloader.retryRateLimitedNovelDownload(isRunning = { true }) {
            attempts++
            if (attempts == 1) throw HttpException(429)
            "chapter"
        }

        assertEquals("chapter", result)
        assertEquals(2, attempts)
        assertEquals(3_500L, testScheduler.currentTime)
    }

    @Test
    fun `second rate limit fails without another retry`() = runTest {
        var attempts = 0
        val error = HttpException(429)
        val thrown = assertThrows<HttpException> {
            Downloader.retryRateLimitedNovelDownload(isRunning = { true }) {
                attempts++
                throw error
            }
        }

        assertSame(error, thrown)
        assertEquals(2, attempts)
        assertEquals(3_500L, testScheduler.currentTime)
    }

    @Test
    fun `other failures and cancellation are never retried`() = runTest {
        for (error in listOf(HttpException(503), CancellationException("cancelled"))) {
            var attempts = 0
            val thrown = assertThrows<Exception> {
                Downloader.retryRateLimitedNovelDownload(isRunning = { true }) {
                    attempts++
                    throw error
                }
            }

            assertSame(error, thrown)
            assertEquals(1, attempts)
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `stopped downloader does not start retry after backoff`() = runTest {
        var attempts = 0
        assertThrows<CancellationException> {
            Downloader.retryRateLimitedNovelDownload(isRunning = { false }) {
                attempts++
                throw HttpException(429)
            }
        }

        assertEquals(1, attempts)
        assertEquals(3_500L, testScheduler.currentTime)
    }

    @Test
    fun `cancelling backoff prevents retry`() = runTest {
        var attempts = 0
        val job = launch {
            Downloader.retryRateLimitedNovelDownload(isRunning = { true }) {
                attempts++
                throw HttpException(429)
            }
        }
        runCurrent()
        advanceTimeBy(1_000)
        job.cancel()
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(1, attempts)
        assertEquals(1_000L, testScheduler.currentTime)
    }
}
