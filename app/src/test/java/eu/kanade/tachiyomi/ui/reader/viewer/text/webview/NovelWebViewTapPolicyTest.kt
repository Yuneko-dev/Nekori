package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NovelWebViewTapPolicyTest {

    private fun tap(target: ReaderGestureTarget, isVideoChapter: Boolean = false) =
        target.tapAction(isVideoChapter = isVideoChapter)

    @Test
    fun `interactive and unclaimed targets do nothing`() {
        assertEquals(ReaderTapAction.NONE, tap(ReaderGestureTarget.BLOCKED))
        assertEquals(ReaderTapAction.NONE, tap(ReaderGestureTarget.BLOCKED, isVideoChapter = true))
    }

    @Test
    fun `image taps bypass tap zones and toggle the reader menu`() {
        assertEquals(ReaderTapAction.TOGGLE_MENU, tap(ReaderGestureTarget.IMAGE))
    }

    // Regression: gating this on a second preference shadowed navigationModeNovel, so every tap
    // zone toggled the menu instead of turning the page.
    @Test
    fun `reader surface reaches the tap zones, which navigationModeNovel alone governs`() {
        assertEquals(ReaderTapAction.TAP_ZONES, tap(ReaderGestureTarget.SURFACE))
        assertEquals(ReaderTapAction.TOGGLE_MENU, tap(ReaderGestureTarget.SURFACE, isVideoChapter = true))
    }

    @Test
    fun `only the reader surface may become a chapter swipe`() {
        assertTrue(ReaderGestureTarget.SURFACE.allowsChapterSwipe(isPaged = false))
        assertFalse(ReaderGestureTarget.IMAGE.allowsChapterSwipe(isPaged = false))
        assertFalse(ReaderGestureTarget.BLOCKED.allowsChapterSwipe(isPaged = false))
    }

    @Test
    fun `paged swipes can start on inline images while modal and interactive targets remain blocked`() {
        assertTrue(ReaderGestureTarget.SURFACE.allowsChapterSwipe(isPaged = true))
        assertTrue(ReaderGestureTarget.IMAGE.allowsChapterSwipe(isPaged = true))
        assertFalse(ReaderGestureTarget.BLOCKED.allowsChapterSwipe(isPaged = true))
    }

    @Test
    fun `video chapters disallow chapter swipe navigation in both scroll and paged modes`() {
        for (isPaged in listOf(false, true)) {
            assertFalse(ReaderGestureTarget.SURFACE.allowsChapterSwipe(isPaged = isPaged, contentType = "video"))
            assertFalse(ReaderGestureTarget.IMAGE.allowsChapterSwipe(isPaged = isPaged, contentType = "video"))
        }
        for (contentType in listOf("novel", "mixed", "image")) {
            assertTrue(ReaderGestureTarget.SURFACE.allowsChapterSwipe(isPaged = false, contentType = contentType))
            assertTrue(ReaderGestureTarget.IMAGE.allowsChapterSwipe(isPaged = true, contentType = contentType))
        }
    }

    @Test
    fun `unknown and missing claims fail closed`() {
        assertEquals(ReaderGestureTarget.SURFACE, ReaderGestureTarget.fromWire("surface"))
        assertEquals(ReaderGestureTarget.IMAGE, ReaderGestureTarget.fromWire("image"))
        assertEquals(ReaderGestureTarget.BLOCKED, ReaderGestureTarget.fromWire("blocked"))
        assertEquals(ReaderGestureTarget.BLOCKED, ReaderGestureTarget.fromWire("SURFACE"))
        assertEquals(ReaderGestureTarget.BLOCKED, ReaderGestureTarget.fromWire(""))
        assertEquals(ReaderGestureTarget.BLOCKED, ReaderGestureTarget.fromWire(null))
    }
}
