package eu.kanade.tachiyomi.util.chapter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ChapterTitleFormatterTest {

    @Test
    fun `blank labels use finite nonnegative numbers only`() {
        ChapterLabelTestContext().use { fixture ->
            val context = fixture.context
            for (blank in listOf("", " \t\r\n", "\u2003")) {
                assertEquals("Chapter 0", context.chapterTitleOrNumber(blank, 0.0))
                assertEquals("Chapter 12.125", context.chapterTitleOrNumber(blank, 12.125))
                val invalidNumbers = listOf(
                    -1.0,
                    -Double.MIN_VALUE,
                    Double.NaN,
                    Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY,
                )
                for (invalid in invalidNumbers) {
                    assertEquals("Chapter", context.chapterTitleOrNumber(blank, invalid))
                }
            }
        }
    }

    @Test
    fun `nonblank names remain byte for byte even with invalid numbers`() {
        ChapterLabelTestContext().use { fixture ->
            val name = " \tSource title\r\n"
            for (number in listOf(0.0, 12.5, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                assertEquals(name, fixture.context.chapterTitleOrNumber(name, number))
            }
        }
    }

    @Test
    fun `labels use the current locale without retaining a localized value`() {
        ChapterLabelTestContext().use { fixture ->
            assertEquals("Chapter 2.5", fixture.context.chapterTitleOrNumber("", 2.5))
            fixture.language = "vi"
            assertEquals("Chương 2.5", fixture.context.chapterTitleOrNumber("", 2.5))
            assertEquals("Chương", fixture.context.chapterTitleOrNumber(" ", Double.NaN))
        }
    }

    @Test
    fun `numeric formatting retains dot precision and is safe across simultaneous callers`() {
        val cases = listOf(
            0.0 to "0",
            1.0 to "1",
            2.5 to "2.5",
            12.125 to "12.125",
            1234.56789 to "1234.568",
            123456.789 to "123456.789",
        )
        val workers = 8
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workers)
        try {
            val tasks = List(workers) { worker ->
                executor.submit {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    repeat(2_000) { iteration ->
                        val (number, expected) = cases[(worker + iteration) % cases.size]
                        assertEquals(expected, formatChapterNumber(number))
                        assertEquals(expected, eu.kanade.presentation.util.formatChapterNumber(number))
                    }
                }
            }
            check(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }
}
