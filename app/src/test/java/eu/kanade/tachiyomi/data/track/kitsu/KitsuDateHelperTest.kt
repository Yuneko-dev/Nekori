package eu.kanade.tachiyomi.data.track.kitsu

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.text.ParseException

class KitsuDateHelperTest {
    @Test
    fun `missing dates use the tracker sentinel while present dates retain milliseconds`() {
        assertNull(KitsuDateHelper.convert(0L))
        assertEquals(0L, KitsuDateHelper.parse(null))
        val timestamp = 1_700_000_000_123L
        assertEquals(timestamp, KitsuDateHelper.parse(KitsuDateHelper.convert(timestamp)))
    }

    @Test
    fun `malformed date is distinguishable from an absent date`() {
        assertThrows(ParseException::class.java) { KitsuDateHelper.parse("unknown") }
    }
}
