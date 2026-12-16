package eu.kanade.domain.ui.model

import android.text.format.DateFormat
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.util.lang.convertEpochMillisZone
import eu.kanade.tachiyomi.util.lang.toDateTimestampString
import eu.kanade.tachiyomi.util.lang.toLocalDate
import eu.kanade.tachiyomi.util.lang.toTimestampString
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Instant
import java.util.TimeZone as JavaTimeZone

class TimeFormatTest {

    @AfterEach
    fun tearDown() {
        unmockkStatic(DateFormat::class)
    }

    @Test
    fun `UiPreferences timeFormat defaults to FOLLOW_LANGUAGE`() {
        val prefs = UiPreferences(InMemoryPreferenceStore())
        assertEquals(TimeFormat.FOLLOW_LANGUAGE, prefs.timeFormat.get())
        assertEquals(
            listOf(
                TimeFormat.FOLLOW_LANGUAGE,
                TimeFormat.FOLLOW_SYSTEM,
                TimeFormat.HOURS_24,
                TimeFormat.HOURS_12,
            ),
            TimeFormat.entries,
        )
    }

    @Test
    fun `timeFormat applies 12h, 24h, follow system, and invalid pattern fallback`() {
        mockkStatic(DateFormat::class)
        every { DateFormat.getBestDateTimePattern(any(), "Hm") } returns "HH:mm"
        every { DateFormat.getBestDateTimePattern(any(), "hm") } returns "h:mm a"

        val instant = Instant.parse("2026-12-16T17:05:00Z")
        val previousTz = JavaTimeZone.getDefault()
        JavaTimeZone.setDefault(JavaTimeZone.getTimeZone("UTC"))
        try {
            val h24 = UiPreferences.timeFormat(TimeFormat.HOURS_24, Locale.US, is24HourSystem = false)
            val h12 = UiPreferences.timeFormat(TimeFormat.HOURS_12, Locale.US, is24HourSystem = true)
            val sys24 = UiPreferences.timeFormat(TimeFormat.FOLLOW_SYSTEM, Locale.US, is24HourSystem = true)
            val sys12 = UiPreferences.timeFormat(TimeFormat.FOLLOW_SYSTEM, Locale.US, is24HourSystem = false)
            val followLang = UiPreferences.timeFormat(TimeFormat.FOLLOW_LANGUAGE, Locale.US, is24HourSystem = true)

            assertEquals("17:05", instant.toTimestampString(h24))
            assertEquals("5:05 PM", instant.toTimestampString(h12))
            assertEquals("17:05", instant.toTimestampString(sys24))
            assertEquals("5:05 PM", instant.toTimestampString(sys12))
            assertFalse(instant.toTimestampString(followLang).isBlank())

            every { DateFormat.getBestDateTimePattern(any(), "Hm") } returns "invalid'unclosed"
            val fallback = UiPreferences.timeFormat(TimeFormat.HOURS_24, Locale.US, is24HourSystem = true)
            assertEquals("17:05", instant.toTimestampString(fallback))

            val combined = UiPreferences.dateTimeFormat("yyyy-MM-dd", TimeFormat.HOURS_24, Locale.US, false)
            assertEquals("2026-12-16 17:05", LocalDateTime(2026, 12, 16, 17, 5).toDateTimestampString(combined))
        } finally {
            JavaTimeZone.setDefault(previousTz)
        }
    }

    @Test
    fun `Instant and epoch date extensions convert dates and zones accurately`() {
        val utcInstant = Instant.parse("2026-06-15T23:30:00Z")
        val millis = utcInstant.toEpochMilliseconds()
        val tokyo = TimeZone.of("Asia/Tokyo")
        val shifted = millis.convertEpochMillisZone(TimeZone.UTC, tokyo)
        // Converting wall-clock 23:30 UTC into Tokyo (+9) shifts epoch back by 9 hours
        assertEquals(millis - 9 * 3600_000L, shifted)

        val previousTz = JavaTimeZone.getDefault()
        JavaTimeZone.setDefault(JavaTimeZone.getTimeZone(ZoneId.of("UTC")))
        try {
            assertEquals(LocalDate(2026, 6, 15), millis.toLocalDate())
            assertEquals(LocalDate(2026, 6, 15), utcInstant.toLocalDate())
            assertTrue(DateTimeFormatter.ISO_LOCAL_TIME.format(java.time.LocalTime.of(17, 5)).startsWith("17:05"))
        } finally {
            JavaTimeZone.setDefault(previousTz)
        }
    }
}
