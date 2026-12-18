package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

class ErrorFormatterTest {

    @Test
    fun reflectedOfflineFailureUsesRootCategoryAndKeepsWrapperDiagnostics() {
        val offline = UnknownHostException("  novels.example  ")
        val error = InvocationTargetException(RuntimeException(" ", offline), "plugin call failed")

        val formatted = ErrorFormatter.format(error)

        assertEquals(ErrorFormatter.Category.NetworkHostNotFound, formatted.category)
        assertEquals("novels.example", formatted.summary)
        assertTrue(formatted.stackTrace.contains("plugin call failed"))
        assertTrue(formatted.stackTrace.contains("Caused by:"))
    }

    @Test
    fun chapterLoadTimeoutHasNetworkCategoryAndKeepsItsCause() {
        val error = TimeoutException("Timed out loading next chapter").apply {
            initCause(IllegalStateException("Page never became ready"))
        }

        val formatted = ErrorFormatter.format(error)

        assertEquals(ErrorFormatter.Category.NetworkTimeout, formatted.category)
        assertEquals("Timed out loading next chapter", formatted.summary)
        assertTrue(formatted.stackTrace.contains("Page never became ready"))
    }

    @Test
    fun javaScriptStackIsKeptOutOfTheSummaryAndIncludedInDiagnostics() {
        val error = JsRuntimeException(
            message = "Network request failed",
            jsStack = "TypeError: Network request failed\n    at plugin.parseChapter (plugin.js:42:10)",
        )

        val formatted = ErrorFormatter.format(error)

        assertEquals(ErrorFormatter.Category.Unknown("JsRuntimeException"), formatted.category)
        assertEquals("Network request failed", formatted.summary)
        assertTrue(formatted.stackTrace.contains("JavaScript stack:"))
        assertTrue(formatted.stackTrace.contains("plugin.parseChapter (plugin.js:42:10)"))
    }

    @Test
    fun unwrapStopsAtSelfCauseAndAtTenWrappers() {
        val self = object : RuntimeException() {
            override val cause: Throwable get() = this
        }
        assertSame(self, ErrorFormatter.unwrap(self))

        val remaining = InvocationTargetException(IOException("unreachable root"))
        val outer = (1..10).fold<Int, Throwable>(remaining) { cause, _ -> InvocationTargetException(cause) }
        assertSame(remaining, ErrorFormatter.unwrap(outer))
    }

    @Test
    fun categorizesReaderFailuresByTheirMostSpecificType() {
        val cases = listOf(
            SocketTimeoutException() to ErrorFormatter.Category.NetworkTimeout,
            ConnectException() to ErrorFormatter.Category.NetworkRefused,
            FileNotFoundException() to ErrorFormatter.Category.FileNotFound,
            IOException() to ErrorFormatter.Category.NetworkIO,
            SecurityException() to ErrorFormatter.Category.StoragePermission,
            IllegalStateException() to ErrorFormatter.Category.SourceError,
            UnsupportedOperationException() to ErrorFormatter.Category.SourceUnsupported,
            OutOfMemoryError() to ErrorFormatter.Category.OutOfMemory,
            IllegalArgumentException() to ErrorFormatter.Category.Unknown("IllegalArgumentException"),
        )
        for ((error, expected) in cases) {
            assertEquals(expected, ErrorFormatter.categorize(error), error.javaClass.simpleName)
        }
    }

    @Test
    fun diagnosticTraceLimitsBothCauseDepthAndFramesPerCause() {
        fun failure(index: Int, cause: Throwable?) = IOException("chapter-$index", cause).apply {
            stackTrace = Array(25) { StackTraceElement("Chapter$index", "load$it", "Reader.kt", it) }
        }

        val error = (6 downTo 0).fold<Int, Throwable?>(null) { cause, index -> failure(index, cause) }
        val trace = ErrorFormatter.format(requireNotNull(error)).stackTrace

        assertEquals(5, trace.lineSequence().count { it == "Caused by:" })
        for (index in 0..5) {
            assertTrue(trace.contains("Chapter$index.load19("))
        }
        assertTrue(!trace.contains(".load20("))
        assertTrue(!trace.contains("chapter-6"))
    }

    @Test
    fun messageLessStorageFailureStillHasAUsefulReaderSummary() {
        val formatted = ErrorFormatter.format(FileNotFoundException())

        assertEquals(ErrorFormatter.Category.FileNotFound, formatted.category)
        assertEquals("FileNotFoundException", formatted.summary)
        assertTrue(formatted.stackTrace.contains("java.io.FileNotFoundException: (no message)"))
    }
}
