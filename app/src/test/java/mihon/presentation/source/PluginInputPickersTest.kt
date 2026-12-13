package mihon.presentation.source

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class PluginInputPickersTest {
    @Test
    fun `reader picker returns six RGB digits to the plugin and keeps an unchanged value verbatim`() {
        assertEquals("#ab00ff", pluginPickedRgb("#ab00ff", 0xFFAB00FF.toInt()))
        assertEquals("#0123AB", pluginPickedRgb("#000000", 0xFF0123AB.toInt()))
        assertEquals("#000000", pluginPickedRgb("bad preset", 0xFF000000.toInt()))
    }

    @Test
    fun `picking a wall date and minute keeps the source offset seconds and milliseconds`() {
        val date = LocalDate.of(2024, 2, 29)
        for (zone in listOf("Z", "+00:00", "-03:30", "+23:59")) {
            val before = "2020-01-01T16:01:59.034$zone"
            assertEquals("2024-02-29T23:17:59.034$zone", pluginPickedDateTime(before, date, 23, 17))
            assertTrue(pluginDateTimeLabel(before).contains(if (zone == "Z") "UTC" else zone))
        }
    }

    @Test
    fun `corrupt restored preset values neither crash display nor preselect a fabricated picker value`() {
        for (bad in listOf("", "yesterday", "2025-02-29T23:12:03.000Z", "2025-02-28T23:12:03.000-00:00")) {
            assertNull(pluginLocalDateTime(bad))
            assertEquals(bad, pluginDateTimeLabel(bad))
        }
        assertNull(pluginRgb(""))
        assertNull(pluginRgb("bad"))
        assertNull(pluginRgb("#+12345"))
        assertEquals(0x011aaF, pluginRgb("#011aaF"))
    }

    @Test
    fun `unchanged timestamp preserves exact wire precision including dates outside default material range`() {
        for (year in listOf(1, 1899, 2200, 9999)) {
            val date = LocalDate.of(year, 12, 31)
            val value = "${date}T00:00:00.000Z"
            assertEquals(value, pluginPickedDateTime(value, date, 0, 0))
        }
    }
}
