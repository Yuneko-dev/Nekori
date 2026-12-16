package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TtsImageAnnouncementTest {

    @Test
    fun `wireMode preserves valid modes and falls back to off`() {
        assertEquals("off", TtsImageAnnouncement.wireMode(TtsImageAnnouncement.MODE_OFF))
        assertEquals("image", TtsImageAnnouncement.wireMode(TtsImageAnnouncement.MODE_IMAGE))
        assertEquals("alt", TtsImageAnnouncement.wireMode(TtsImageAnnouncement.MODE_ALT))
        assertEquals("off", TtsImageAnnouncement.wireMode(null))
        assertEquals("off", TtsImageAnnouncement.wireMode("unknown"))
    }

    @Test
    fun `placeholderFor is null when off or unknown`() {
        assertNull(TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_OFF, "alt"))
        assertNull(TtsImageAnnouncement.placeholderFor("invalid", "alt"))
    }

    @Test
    fun `placeholderFor image mode ignores alt text and uses localized label`() {
        assertEquals("Image.", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_IMAGE, "A chart"))
        assertEquals(
            "Hình ảnh.",
            TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_IMAGE, "A chart", "Hình ảnh"),
        )
    }

    @Test
    fun `placeholderFor alt mode leads with label collapses whitespace and keeps terminal punctuation`() {
        assertEquals(
            "Image. A sunset over the sea.",
            TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "  A sunset over the sea.  "),
        )
        assertEquals(
            "Image. Line one. Line two!",
            TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "Line one.\n  Line two!"),
        )
        assertEquals("Image. Really?", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "Really?"))
        assertEquals("Image. 風景。", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "風景。"))
        assertEquals("Image. 驚いた！", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "驚いた！"))
        assertEquals("Image. 本当？", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "本当？"))
        assertEquals("Image.", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, "   "))
        assertEquals("Image.", TtsImageAnnouncement.placeholderFor(TtsImageAnnouncement.MODE_ALT, null))
    }
}
