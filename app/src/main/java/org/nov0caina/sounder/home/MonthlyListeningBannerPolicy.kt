package org.nov0caina.sounder.home

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Renderable visibility contract for the monthly listening summary banner in Your Library.
 */
sealed interface MonthlyBannerUiState {
    data object Hidden : MonthlyBannerUiState

    data class Visible(
        val totalMs: Long,
        val hours: Int,
        val minutes: Int,
    ) : MonthlyBannerUiState
}

/**
 * Pure domain policy governing temporary snooze dismissal and automatic reappearance of the
 * monthly listening summary banner without modifying the permanent Settings preference.
 */
object MonthlyListeningBannerPolicy {
    const val SNOOZE_DURATION_MS: Long = 7L * 24L * 60L * 60L * 1000L
    const val MIN_DISPLAY_DURATION_MS: Long = 60_000L

    /**
     * Returns the calendar month identifier formatted as `YYYY-MM` in [timeZone].
     */
    fun monthKeyForTimestamp(
        timestampMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = timestampMs }
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        return String.format(Locale.US, "%04d-%02d", year, month)
    }

    /**
     * Returns the epoch millisecond timestamp at 00:00:00.000 on the 1st day of the calendar
     * month preceding [timestampMs] in [timeZone].
     */
    fun previousMonthStartMs(
        timestampMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = timestampMs
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MONTH, -1)
        }
        return cal.timeInMillis
    }

    /**
     * Evaluates whether a temporary banner snooze is still in effect.
     *
     * A snooze expires after 7 days or when a new calendar month starts (whichever occurs first).
     * Backward clock skew (`dismissedAtMs > nowMs`) invalidates the snooze so the banner cannot
     * stay trapped hidden.
     */
    fun isSnoozeActive(
        dismissedAtMs: Long,
        dismissedMonthKey: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Boolean {
        if (dismissedAtMs <= 0L || dismissedMonthKey.isBlank()) return false
        if (dismissedAtMs > nowMs) return false
        val currentMonthKey = monthKeyForTimestamp(nowMs, timeZone)
        if (dismissedMonthKey != currentMonthKey) return false
        return (nowMs - dismissedAtMs) < SNOOZE_DURATION_MS
    }

    /**
     * Computes the exhaustive [MonthlyBannerUiState] from local preferences and monthly totals.
     */
    fun evaluate(
        insightsEnabled: Boolean,
        masterBannerEnabled: Boolean,
        monthlyPlayedMs: Long,
        dismissedAtMs: Long,
        dismissedMonthKey: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): MonthlyBannerUiState {
        if (!insightsEnabled || !masterBannerEnabled) return MonthlyBannerUiState.Hidden
        if (monthlyPlayedMs < MIN_DISPLAY_DURATION_MS) return MonthlyBannerUiState.Hidden
        if (isSnoozeActive(dismissedAtMs, dismissedMonthKey, nowMs, timeZone)) {
            return MonthlyBannerUiState.Hidden
        }
        val totalMinutes = (monthlyPlayedMs / MIN_DISPLAY_DURATION_MS).toInt()
        return MonthlyBannerUiState.Visible(
            totalMs = monthlyPlayedMs,
            hours = totalMinutes / 60,
            minutes = totalMinutes % 60,
        )
    }
}
