package org.nov0caina.sounder.home

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToInt
import org.nov0caina.sounder.online.db.PlaybackRecord

enum class ListeningTimeBucket {
    MORNING,
    AFTERNOON,
    EVENING,
    NIGHT,
}

data class MonthlyTopArtist(
    val name: String,
    val playCount: Int,
    val totalMs: Long,
    val artworkUrl: String?,
    val sampleTracks: List<PlaybackRecord>,
)

data class MonthlyTopTrack(
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long,
    val artworkUrl: String?,
    val sourceType: String,
    val playCount: Int,
    val totalMs: Long,
)

data class MonthlyDelta(
    val deltaMs: Long,
    val percentChange: Int,
)

data class MonthlyListeningInsights(
    val currentMonthMs: Long,
    val previousMonthMs: Long,
    val delta: MonthlyDelta?,
    val activeDays: Int,
    val totalPlays: Int,
    val peakTimeOfDay: ListeningTimeBucket?,
    val localPercent: Int,
    val streamPercent: Int,
    val topArtists: List<MonthlyTopArtist>,
    val topTracks: List<MonthlyTopTrack>,
    val heroArtworkUrl: String?,
)

sealed interface MonthlyInsightsSheetState {
    data object Loading : MonthlyInsightsSheetState

    data object Empty : MonthlyInsightsSheetState

    data class Ready(val insights: MonthlyListeningInsights) : MonthlyInsightsSheetState
}

/**
 * Pure Kotlin aggregator computing on-device monthly listening insights from bounded
 * [PlaybackRecord] snapshots. Safe to execute on a background compute dispatcher.
 */
object MonthlyListeningInsightsAggregator {
    private const val MAX_TOP_ITEMS = 3

    fun aggregate(
        currentMonthRecords: List<PlaybackRecord>,
        previousMonthRecords: List<PlaybackRecord>,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): MonthlyInsightsSheetState {
        val currentMonthMs = currentMonthRecords.sumOf { it.playedMs.coerceAtLeast(0L) }
        if (currentMonthRecords.isEmpty() ||
            currentMonthMs < MonthlyListeningBannerPolicy.MIN_DISPLAY_DURATION_MS
        ) {
            return MonthlyInsightsSheetState.Empty
        }

        val previousMonthMs = previousMonthRecords.sumOf { it.playedMs.coerceAtLeast(0L) }
        val delta =
            if (previousMonthMs >= MonthlyListeningBannerPolicy.MIN_DISPLAY_DURATION_MS) {
                val diff = currentMonthMs - previousMonthMs
                val pct = ((diff.toDouble() / previousMonthMs.toDouble()) * 100.0).roundToInt()
                MonthlyDelta(deltaMs = diff, percentChange = pct)
            } else {
                null
            }

        val cal = Calendar.getInstance(timeZone)
        val activeDayKeys = HashSet<Int>()
        val timeBucketMs = LongArray(4)
        var localMs = 0L
        var streamMs = 0L

        for (record in currentMonthRecords) {
            val played = record.playedMs.coerceAtLeast(0L)
            cal.timeInMillis = record.timestamp
            val dayKey = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
            activeDayKeys.add(dayKey)

            val bucketIndex = record.timeOfDay
            if (bucketIndex in timeBucketMs.indices) {
                timeBucketMs[bucketIndex] += played
            }

            if (record.sourceType == PlaybackRecord.SOURCE_LOCAL) {
                localMs += played
            } else {
                streamMs += played
            }
        }

        val peakBucket =
            timeBucketMs.indices
                .maxByOrNull { timeBucketMs[it] }
                ?.takeIf { timeBucketMs[it] > 0L }
                ?.let { index ->
                    when (index) {
                        PlaybackRecord.TIME_MORNING -> ListeningTimeBucket.MORNING
                        PlaybackRecord.TIME_AFTERNOON -> ListeningTimeBucket.AFTERNOON
                        PlaybackRecord.TIME_EVENING -> ListeningTimeBucket.EVENING
                        else -> ListeningTimeBucket.NIGHT
                    }
                }

        val sourceTotal = localMs + streamMs
        val localPercent =
            if (sourceTotal > 0L) {
                ((localMs.toDouble() / sourceTotal.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
            } else {
                0
            }
        val streamPercent = if (sourceTotal > 0L) 100 - localPercent else 0

        val topArtists =
            currentMonthRecords
                .filter { it.artist.isNotBlank() }
                .groupBy { it.artist.trim().lowercase() }
                .values
                .map { group ->
                    val latest = group.maxByOrNull { it.timestamp } ?: group.first()
                    val bestArtwork = group.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }
                    val uniqueTracks =
                        group
                            .distinctBy { "${it.trackId}|${it.title.trim().lowercase()}" }
                            .take(10)
                    MonthlyTopArtist(
                        name = latest.artist.trim(),
                        playCount = group.size,
                        totalMs = group.sumOf { it.playedMs.coerceAtLeast(0L) },
                        artworkUrl = bestArtwork,
                        sampleTracks = uniqueTracks,
                    )
                }
                .sortedWith(compareByDescending<MonthlyTopArtist> { it.totalMs }.thenByDescending { it.playCount })
                .take(MAX_TOP_ITEMS)

        val topTracks =
            currentMonthRecords
                .filter { it.title.isNotBlank() }
                .groupBy { "${it.title.trim().lowercase()}|${it.artist.trim().lowercase()}" }
                .values
                .map { group ->
                    val latest = group.maxByOrNull { it.timestamp } ?: group.first()
                    val bestArtwork = group.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }
                    val preferredRecord =
                        group.firstOrNull {
                            it.sourceType == PlaybackRecord.SOURCE_STREAM && it.trackId.isNotBlank()
                        } ?: latest
                    MonthlyTopTrack(
                        trackId = preferredRecord.trackId,
                        title = latest.title.trim(),
                        artist = latest.artist.trim(),
                        album = latest.album,
                        durationMs = latest.durationMs,
                        artworkUrl = bestArtwork,
                        sourceType = preferredRecord.sourceType,
                        playCount = group.size,
                        totalMs = group.sumOf { it.playedMs.coerceAtLeast(0L) },
                    )
                }
                .sortedWith(compareByDescending<MonthlyTopTrack> { it.playCount }.thenByDescending { it.totalMs })
                .take(MAX_TOP_ITEMS)

        val heroArtworkUrl =
            topTracks.firstOrNull { !it.artworkUrl.isNullOrBlank() }?.artworkUrl
                ?: topArtists.firstOrNull { !it.artworkUrl.isNullOrBlank() }?.artworkUrl

        return MonthlyInsightsSheetState.Ready(
            MonthlyListeningInsights(
                currentMonthMs = currentMonthMs,
                previousMonthMs = previousMonthMs,
                delta = delta,
                activeDays = activeDayKeys.size,
                totalPlays = currentMonthRecords.size,
                peakTimeOfDay = peakBucket,
                localPercent = localPercent,
                streamPercent = streamPercent,
                topArtists = topArtists,
                topTracks = topTracks,
                heroArtworkUrl = heroArtworkUrl,
            )
        )
    }
}
