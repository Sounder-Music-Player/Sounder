package org.nov0caina.sounder.home

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.online.db.PlaybackRecord

class MonthlyListeningInsightsAggregatorTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcMs(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, month - 1, day, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun record(
        trackId: String,
        title: String,
        artist: String,
        playedMs: Long,
        timestamp: Long,
        timeOfDay: Int = PlaybackRecord.TIME_EVENING,
        sourceType: String = PlaybackRecord.SOURCE_STREAM,
        artworkUrl: String? = null,
    ) = PlaybackRecord(
        trackId = trackId,
        title = title,
        artist = artist,
        durationMs = playedMs,
        playedMs = playedMs,
        timestamp = timestamp,
        timeOfDay = timeOfDay,
        dayOfWeek = Calendar.MONDAY,
        sourceType = sourceType,
        artworkUrl = artworkUrl,
    )

    @Test
    fun returnsEmptyWhenCurrentMonthHasNoQualifyingListening() {
        val state = MonthlyListeningInsightsAggregator.aggregate(
            currentMonthRecords = emptyList(),
            previousMonthRecords = emptyList(),
            timeZone = utc,
        )
        assertEquals(MonthlyInsightsSheetState.Empty, state)

        val underMinute = MonthlyListeningInsightsAggregator.aggregate(
            currentMonthRecords = listOf(record("1", "Short", "Artist", 30_000L, utcMs(2026, 12, 5))),
            previousMonthRecords = emptyList(),
            timeZone = utc,
        )
        assertEquals(MonthlyInsightsSheetState.Empty, underMinute)
    }

    @Test
    fun computesMetricsDeltaAndCapsTopThree() {
        val current = listOf(
            record("t1", "song a", "artist 1", 180_000L, utcMs(2026, 12, 1), PlaybackRecord.TIME_NIGHT, PlaybackRecord.SOURCE_LOCAL, ""),
            record("t1", "Song A", "Artist 1", 180_000L, utcMs(2026, 12, 2), PlaybackRecord.TIME_NIGHT, PlaybackRecord.SOURCE_STREAM, "https://img/a.jpg"),
            record("t2", "Song B", "Artist 2", 240_000L, utcMs(2026, 12, 2), PlaybackRecord.TIME_EVENING, PlaybackRecord.SOURCE_STREAM, "https://img/b.jpg"),
            record("t3", "Song C", "Artist 3", 120_000L, utcMs(2026, 12, 3), PlaybackRecord.TIME_MORNING, PlaybackRecord.SOURCE_LOCAL),
            record("t4", "Song D", "Artist 4", 60_000L, utcMs(2026, 12, 4), PlaybackRecord.TIME_AFTERNOON, PlaybackRecord.SOURCE_STREAM),
        )
        val previous = listOf(
            record("p1", "Old", "Artist 1", 600_000L, utcMs(2026, 11, 10)),
        )

        val result = MonthlyListeningInsightsAggregator.aggregate(current, previous, utc)
        assertTrue(result is MonthlyInsightsSheetState.Ready)
        val insights = (result as MonthlyInsightsSheetState.Ready).insights

        assertEquals(780_000L, insights.currentMonthMs)
        assertEquals(600_000L, insights.previousMonthMs)
        assertEquals(MonthlyDelta(deltaMs = 180_000L, percentChange = 30), insights.delta)
        assertEquals(4, insights.activeDays)
        assertEquals(5, insights.totalPlays)
        assertEquals(ListeningTimeBucket.NIGHT, insights.peakTimeOfDay)
        assertEquals(100, insights.localPercent + insights.streamPercent)
        assertEquals(38, insights.localPercent)
        assertEquals(62, insights.streamPercent)
        assertEquals(3, insights.topArtists.size)
        assertEquals("Artist 1", insights.topArtists[0].name)
        assertEquals("https://img/a.jpg", insights.topArtists[0].artworkUrl)
        assertEquals(3, insights.topTracks.size)
        assertEquals("Song A", insights.topTracks[0].title)
        assertEquals(2, insights.topTracks[0].playCount)
        assertEquals(PlaybackRecord.SOURCE_STREAM, insights.topTracks[0].sourceType)
        assertEquals("https://img/a.jpg", insights.heroArtworkUrl)
    }

    @Test
    fun omitsDeltaWhenPreviousMonthIsEmptyAndHandlesNegativeDelta() {
        val current = listOf(
            record("t1", "Song A", "Artist 1", 300_000L, utcMs(2026, 12, 5)),
        )
        val noPrev = MonthlyListeningInsightsAggregator.aggregate(current, emptyList(), utc)
        assertNull((noPrev as MonthlyInsightsSheetState.Ready).insights.delta)

        val largerPrev = listOf(
            record("p1", "Old", "Artist 1", 600_000L, utcMs(2026, 11, 10)),
        )
        val neg = MonthlyListeningInsightsAggregator.aggregate(current, largerPrev, utc)
        assertEquals(
            MonthlyDelta(deltaMs = -300_000L, percentChange = -50),
            (neg as MonthlyInsightsSheetState.Ready).insights.delta,
        )
    }
}
