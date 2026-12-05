package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.util.chapter.ChapterLabelTestContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderDisplayPolicyTest {

    @Test
    fun `chapter display modes avoid blank and double numbered labels`() {
        ChapterLabelTestContext("vi").use { fixture ->
            val context = fixture.context
            for (mode in 0..2) {
                assertEquals("Chương 2.5", context.readerChapterTitle(" \t", 2.5, mode))
                assertEquals("Chương", context.readerChapterTitle("", Double.NaN, mode))
                assertEquals("Source title", context.readerChapterTitle("Source title", -1.0, mode))
            }
            assertEquals(" Source title ", context.readerChapterTitle(" Source title ", 2.5, 0))
            assertEquals("Chương 2.5", context.readerChapterTitle("Source title", 2.5, 1))
            assertEquals("Chương 2.5: Source title", context.readerChapterTitle("Source title", 2.5, 2))
        }
    }

    @Test
    fun `status bar respects both preference toggles without duplicating fallback`() {
        ChapterLabelTestContext().use { fixture ->
            val context = fixture.context
            assertNull(context.readerStatusBarChapterText("Title", 0.0, showNumber = false, showTitle = false))
            assertNull(context.readerStatusBarChapterText("Title", Double.NaN, showNumber = true, showTitle = false))
            assertEquals("Chapter 0", context.readerStatusBarChapterText("", 0.0, showNumber = true, showTitle = false))
            assertEquals(
                "Chapter 0",
                context.readerStatusBarChapterText(" \n", 0.0, showNumber = true, showTitle = true),
            )
            assertEquals("Chapter 0", context.readerStatusBarChapterText("", 0.0, showNumber = false, showTitle = true))
            assertEquals("Chapter", context.readerStatusBarChapterText("", -1.0, showNumber = true, showTitle = true))
            assertEquals(
                "Title",
                context.readerStatusBarChapterText("Title", 2.5, showNumber = false, showTitle = true),
            )
            assertEquals(
                "Chapter 2.5: Title",
                context.readerStatusBarChapterText("Title", 2.5, showNumber = true, showTitle = true),
            )
            fixture.language = "vi"
            assertEquals("Chương 0", context.readerStatusBarChapterText("", 0.0, showNumber = false, showTitle = true))
        }
    }

    @Test
    fun `system bars policy is video first then selection then menu and immersive preference`() {
        val flags = listOf(false, true)
        for (video in flags) {
            for (selection in flags) {
                for (menu in flags) {
                    for (fullscreen in flags) {
                        val expected = when {
                            video -> false
                            selection -> true
                            menu -> true
                            else -> !fullscreen
                        }
                        assertEquals(expected, shouldShowReaderSystemBars(video, selection, menu, fullscreen))
                    }
                }
            }
        }
    }
}
