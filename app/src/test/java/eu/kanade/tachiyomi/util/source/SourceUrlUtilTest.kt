package eu.kanade.tachiyomi.util.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.Source
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SourceUrlUtilTest {

    @Test
    fun `explicit work links pass opaque paths and preserve resolver output`() = runTest {
        val source = mockk<JsSource>()
        val paths = listOf(
            "novel//part/#section",
            "//source.invalid/book",
            "https://archive.invalid/https://source.invalid/book",
            "https//source.invalid/book",
        )
        for (path in paths) {
            val resolved = "https://resolved.invalid/$path"
            coEvery { source.resolveUrl(path, isNovel = true) } returns resolved
            assertEquals(resolved, source.resolveWorkUrl(path))
            coVerify(exactly = 1) { source.resolveUrl(path, isNovel = true) }
        }
    }

    @Test
    fun `failed JS resolution retains the exact raw identity`() = runTest {
        val source = mockk<JsSource>()
        val path = " /novel//part/#fragment "
        coEvery { source.resolveUrl(path, isNovel = true) } throws IllegalStateException("Unavailable")
        assertEquals(path, source.resolveWorkUrl(path))
    }

    @Test
    fun `JS resolution cancellation propagates`() = runTest {
        val source = mockk<JsSource>()
        val cancellation = CancellationException("Stopped")
        coEvery { source.resolveUrl(any(), isNovel = true) } throws cancellation
        assertSame(cancellation, assertThrows<CancellationException> { source.resolveWorkUrl("/book") })
    }

    @Test
    fun `non JS source work links retain raw paths`() = runTest {
        val source = mockk<Source>()
        for (path in listOf("/book//one", "https://source.invalid/book", "file:///books/a.epub")) {
            assertEquals(path, source.resolveWorkUrl(path))
        }
    }
}
