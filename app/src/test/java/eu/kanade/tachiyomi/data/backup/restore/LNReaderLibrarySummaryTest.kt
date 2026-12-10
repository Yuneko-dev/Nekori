package eu.kanade.tachiyomi.data.backup.restore

import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LNReaderLibrarySummaryTest {
    @Test
    fun `preflight counts local novels separately and totals only remote chapters`() {
        val summary = LNReaderLibrarySummary()
        summary.add(LNReaderNovelSummary("First remote", false, LNReaderChapterCounts(4, 2)))
        summary.add(LNReaderNovelSummary("Local", true, LNReaderChapterCounts(7, 7)))
        summary.add(LNReaderNovelSummary("Second remote", false, LNReaderChapterCounts(3, 1)))

        assertAll(
            { assertEquals(2, summary.novelCount) },
            { assertEquals(1, summary.localNovelCount) },
            { assertEquals(7, summary.chapterCount) },
            { assertEquals(3, summary.downloadedChapterCount) },
        )
    }

    @Test
    fun `nameless records contribute neither novels nor chapters to preflight`() {
        val summary = LNReaderLibrarySummary()
        summary.add(LNReaderNovelSummary("", true, LNReaderChapterCounts(1, 1)))
        summary.add(LNReaderNovelSummary(" \t", false, LNReaderChapterCounts(5, 3)))

        assertAll(
            { assertEquals(0, summary.novelCount) },
            { assertEquals(0, summary.localNovelCount) },
            { assertEquals(0, summary.chapterCount) },
            { assertEquals(0, summary.downloadedChapterCount) },
        )
    }
}
