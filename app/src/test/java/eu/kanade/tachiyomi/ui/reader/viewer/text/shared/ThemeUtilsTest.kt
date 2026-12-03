package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Tests for the pure, Android-free helpers in ThemeUtils.
 *
 * getThemeColors / getThemeTokens require an Android Context (Material theme attribute
 * resolution) and are not testable in JVM unit tests without Robolectric.
 * colorToHex is the pure extracted piece that warrants unit test coverage.
 */
class ThemeUtilsTest {

    // ── colorToHex ────────────────────────────────────────────────────────────

    @Test
    fun `colorToHex formats white correctly`() {
        assertEquals("#FFFFFF", ThemeUtils.colorToHex(0xFFFFFFFF.toInt()))
    }

    @Test
    fun `colorToHex formats black correctly`() {
        assertEquals("#000000", ThemeUtils.colorToHex(0xFF000000.toInt()))
    }

    @Test
    fun `colorToHex strips alpha channel`() {
        // Two colors with different alpha but same RGB must produce same hex
        val opaque = 0xFF123456.toInt()
        val transparent = 0x00123456
        assertEquals(ThemeUtils.colorToHex(opaque), ThemeUtils.colorToHex(transparent))
        assertEquals("#123456", ThemeUtils.colorToHex(opaque))
    }

    @Test
    fun `colorToHex uses uppercase hex digits`() {
        val result = ThemeUtils.colorToHex(0xFFABCDEF.toInt())
        assertTrue(result == result.uppercase(), "expected uppercase: $result")
    }

    @Test
    fun `colorToHex pads short values to 6 digits`() {
        // Color #00000F must be zero-padded, not "#F"
        assertEquals("#00000F", ThemeUtils.colorToHex(0xFF00000F.toInt()))
    }

    @Test
    fun `colorToHex always starts with hash`() {
        val result = ThemeUtils.colorToHex(0xFF006A6A.toInt())
        assertTrue(result.startsWith("#"), "expected # prefix: $result")
        assertEquals(7, result.length)
    }

    // ── ThemeTokens data class ────────────────────────────────────────────────

    @Test
    fun `ThemeTokens equality holds for identical values`() {
        val a = ThemeUtils.ThemeTokens(cssVariables = ":root {}", jsObject = "{}")
        val b = ThemeUtils.ThemeTokens(cssVariables = ":root {}", jsObject = "{}")
        assertEquals(a, b)
    }

    @Test
    fun `ThemeTokens stores css and js independently`() {
        val tokens = ThemeUtils.ThemeTokens(cssVariables = "css", jsObject = "js")
        assertEquals("css", tokens.cssVariables)
        assertEquals("js", tokens.jsObject)
    }

    @Test
    fun `default custom text follows the effective background`() {
        assertEquals(
            0xFFE0E0E0.toInt(),
            ThemeUtils.customThemeColors(0xFF121212.toInt(), 0, 0xFFFFFFFF.toInt()).second,
        )
        assertEquals(
            0xFF000000.toInt(),
            ThemeUtils.customThemeColors(0xFFF4ECD8.toInt(), 0, 0xFFFFFFFF.toInt()).second,
        )
    }

    @Test
    fun `alpha custom background chooses default text against its app surface`() {
        val onLight = ThemeUtils.customThemeColors(0x80121212.toInt(), 0, 0xFFFFFFFF.toInt())
        val onDark = ThemeUtils.customThemeColors(0x80121212.toInt(), 0, 0xFF121212.toInt())

        assertEquals(0xFF000000.toInt(), onLight.second)
        assertEquals(0xFFE0E0E0.toInt(), onDark.second)
        assertEquals(0x80121212.toInt(), onDark.first)
    }

    @Test
    fun `explicit custom text remains authored even when low contrast`() {
        assertEquals(
            0xFF222222.toInt(),
            ThemeUtils.customThemeColors(0xFFFFFFFF.toInt(), 0xFF222222.toInt(), 0xFFFFFFFF.toInt()).second,
        )
    }

    @Test
    fun `contrast ratio accounts for alpha`() {
        val opaque = ThemeUtils.contrastRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        val translucent = ThemeUtils.contrastRatio(0x80000000.toInt(), 0xFFFFFFFF.toInt())
        assertTrue(translucent in 3.9..4.1)
        assertTrue(translucent < opaque)
    }

    @Test
    fun `non app surface roles follow reader colors`() {
        val roles = requireNotNull(ThemeUtils.readerSurfaceRoles("dark", 0xFF121212.toInt(), 0xFFE0E0E0.toInt()))
        assertEquals(0xFF121212.toInt(), roles.background)
        assertEquals(0xFFE0E0E0.toInt(), roles.onSurface)
    }

    @Test
    fun `app surface roles remain delegated to material theme`() {
        assertEquals(null, ThemeUtils.readerSurfaceRoles("app", 0xFFFFFFFF.toInt(), 0xFF000000.toInt()))
    }

    @Test
    fun `reader accent falls back only when it lacks contrast`() {
        assertEquals(
            0xFFE0E0E0.toInt(),
            ThemeUtils.readableAccentColor(0xFF121212.toInt(), 0xFF121212.toInt(), 0xFFE0E0E0.toInt()),
        )
        assertEquals(
            0xFF006A6A.toInt(),
            ThemeUtils.readableAccentColor(0xFF006A6A.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
        )
    }

    @Test
    fun `colorToCss preserves alpha`() {
        assertEquals("#123456", ThemeUtils.colorToCss(0xFF123456.toInt()))
        assertEquals("rgba(18,52,86,0.502)", ThemeUtils.colorToCss(0x80123456.toInt()))
    }

    @Test
    fun `system bar contrast uses custom background composited over app surface`() {
        assertEquals(
            0xFF888888.toInt(),
            ThemeUtils.effectiveSystemBarBackground(0x80121212.toInt(), 0xFFFFFFFF.toInt()),
        )
        assertEquals(
            0xFF121212.toInt(),
            ThemeUtils.effectiveSystemBarBackground(0xFF121212.toInt(), 0xFFFFFFFF.toInt()),
        )
    }
}
