package tachiyomi.domain.manga.interactor

import io.kotest.matchers.shouldBe
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test

class ReleasePatternTest {

    @Test
    fun `EveryDays nearest breaks midpoint ties in favor of the earlier day`() {
        val pattern = ReleasePattern.EveryDays(days = 4, onSchedule = LocalDate.parse("2026-01-01"))

        pattern.nextAfter(LocalDate.parse("2026-01-01")) shouldBe LocalDate.parse("2026-01-05")
        pattern.previousBefore(LocalDate.parse("2026-01-05")) shouldBe LocalDate.parse("2026-01-01")
        pattern.nearest(LocalDate.parse("2026-01-03")) shouldBe LocalDate.parse("2026-01-01")
        pattern.nearest(LocalDate.parse("2026-01-04")) shouldBe LocalDate.parse("2026-01-05")
    }

    @Test
    fun `DaysOfMonth clamps day 31 to month end across leap and non-leap February`() {
        val pattern = ReleasePattern.DaysOfMonth(setOf(31))

        pattern.nextAfter(LocalDate.parse("2024-01-31")) shouldBe LocalDate.parse("2024-02-29")
        pattern.nextAfter(LocalDate.parse("2025-01-31")) shouldBe LocalDate.parse("2025-02-28")
        pattern.previousBefore(LocalDate.parse("2025-03-01")) shouldBe LocalDate.parse("2025-02-28")
    }

    @Test
    fun `WeekdayOfMonth LAST_WEEK finds final occurrence across 4-week and 5-week months`() {
        val pattern = ReleasePattern.WeekdayOfMonth(ReleasePattern.LAST_WEEK, DayOfWeek.FRIDAY)

        pattern.nextAfter(LocalDate.parse("2026-01-30")) shouldBe LocalDate.parse("2026-02-27")
        pattern.nextAfter(LocalDate.parse("2026-04-24")) shouldBe LocalDate.parse("2026-05-29")
        pattern.previousBefore(LocalDate.parse("2026-05-29")) shouldBe LocalDate.parse("2026-04-24")
    }

    @Test
    fun `Batches steps through consecutive release days then jumps to next batch`() {
        val pattern = ReleasePattern.Batches(every = 14, onSchedule = LocalDate.parse("2026-01-01"), length = 3)

        pattern.nextAfter(LocalDate.parse("2026-01-01")) shouldBe LocalDate.parse("2026-01-02")
        pattern.nextAfter(LocalDate.parse("2026-01-02")) shouldBe LocalDate.parse("2026-01-03")
        pattern.nextAfter(LocalDate.parse("2026-01-03")) shouldBe LocalDate.parse("2026-01-15")
        pattern.previousBefore(LocalDate.parse("2026-01-15")) shouldBe LocalDate.parse("2026-01-03")
    }
}
