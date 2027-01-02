package org.nov0caina.sounder.home

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonthlyListeningBannerPolicyTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcMs(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun hiddenWhenUnderOneMinute() {
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = true,
            monthlyPlayedMs = 59_999L,
            dismissedAtMs = 0L,
            dismissedMonthKey = "",
            nowMs = utcMs(2026, 12, 10),
            timeZone = utc,
        )
        assertEquals(MonthlyBannerUiState.Hidden, state)
    }

    @Test
    fun hiddenWhenInsightsDisabled() {
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = false,
            masterBannerEnabled = true,
            monthlyPlayedMs = 5 * 60_000L,
            dismissedAtMs = 0L,
            dismissedMonthKey = "",
            nowMs = utcMs(2026, 12, 10),
            timeZone = utc,
        )
        assertEquals(MonthlyBannerUiState.Hidden, state)
    }

    @Test
    fun hiddenWhenMasterSettingDisabledForUpgradeSafety() {
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = false,
            monthlyPlayedMs = 125 * 60_000L,
            dismissedAtMs = 0L,
            dismissedMonthKey = "",
            nowMs = utcMs(2026, 12, 10),
            timeZone = utc,
        )
        assertEquals(MonthlyBannerUiState.Hidden, state)
    }

    @Test
    fun snoozeActiveWithinSevenDaysSameMonth() {
        val dismissedAt = utcMs(2026, 12, 10, 12, 0)
        val sixDaysLater = dismissedAt + MonthlyListeningBannerPolicy.SNOOZE_DURATION_MS - 1L
        val monthKey = MonthlyListeningBannerPolicy.monthKeyForTimestamp(dismissedAt, utc)

        assertTrue(
            MonthlyListeningBannerPolicy.isSnoozeActive(dismissedAt, monthKey, sixDaysLater, utc)
        )
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = true,
            monthlyPlayedMs = 187 * 60_000L,
            dismissedAtMs = dismissedAt,
            dismissedMonthKey = monthKey,
            nowMs = sixDaysLater,
            timeZone = utc,
        )
        assertEquals(MonthlyBannerUiState.Hidden, state)
    }

    @Test
    fun snoozeExpiresAtExactlySevenDays() {
        val dismissedAt = utcMs(2026, 12, 10, 12, 0)
        val sevenDaysLater = dismissedAt + MonthlyListeningBannerPolicy.SNOOZE_DURATION_MS
        val monthKey = MonthlyListeningBannerPolicy.monthKeyForTimestamp(dismissedAt, utc)

        assertFalse(
            MonthlyListeningBannerPolicy.isSnoozeActive(dismissedAt, monthKey, sevenDaysLater, utc)
        )
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = true,
            monthlyPlayedMs = 187 * 60_000L,
            dismissedAtMs = dismissedAt,
            dismissedMonthKey = monthKey,
            nowMs = sevenDaysLater,
            timeZone = utc,
        )
        assertEquals(
            MonthlyBannerUiState.Visible(totalMs = 187 * 60_000L, hours = 3, minutes = 7),
            state,
        )
    }

    @Test
    fun snoozeExpiresOnNewCalendarMonthBeforeSevenDays() {
        val dismissedAt = utcMs(2026, 12, 29, 20, 0)
        val janFirst = utcMs(2027, 1, 1, 0, 5)
        val monthKey = MonthlyListeningBannerPolicy.monthKeyForTimestamp(dismissedAt, utc)

        assertFalse(
            MonthlyListeningBannerPolicy.isSnoozeActive(dismissedAt, monthKey, janFirst, utc)
        )
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = true,
            monthlyPlayedMs = 120_000L,
            dismissedAtMs = dismissedAt,
            dismissedMonthKey = monthKey,
            nowMs = janFirst,
            timeZone = utc,
        )
        assertEquals(
            MonthlyBannerUiState.Visible(totalMs = 120_000L, hours = 0, minutes = 2),
            state,
        )
    }

    @Test
    fun backwardClockSkewInvalidatesSnooze() {
        val futureDismiss = utcMs(2026, 12, 20, 12, 0)
        val currentNow = utcMs(2026, 12, 15, 12, 0)
        val monthKey = MonthlyListeningBannerPolicy.monthKeyForTimestamp(futureDismiss, utc)

        assertFalse(
            MonthlyListeningBannerPolicy.isSnoozeActive(futureDismiss, monthKey, currentNow, utc)
        )
    }

    @Test
    fun undoClearedSnoozeRestoresVisibility() {
        val state = MonthlyListeningBannerPolicy.evaluate(
            insightsEnabled = true,
            masterBannerEnabled = true,
            monthlyPlayedMs = 95 * 60_000L,
            dismissedAtMs = 0L,
            dismissedMonthKey = "",
            nowMs = utcMs(2026, 12, 10),
            timeZone = utc,
        )
        assertEquals(
            MonthlyBannerUiState.Visible(totalMs = 95 * 60_000L, hours = 1, minutes = 35),
            state,
        )
    }

    @Test
    fun previousMonthStartMsHandlesYearRollover() {
        val janNow = utcMs(2027, 1, 18, 9, 30)
        assertEquals(
            utcMs(2026, 12, 1, 0, 0),
            MonthlyListeningBannerPolicy.previousMonthStartMs(janNow, utc),
        )
        val marchNow = utcMs(2026, 3, 5, 22, 15)
        assertEquals(
            utcMs(2026, 2, 1, 0, 0),
            MonthlyListeningBannerPolicy.previousMonthStartMs(marchNow, utc),
        )
    }
}
