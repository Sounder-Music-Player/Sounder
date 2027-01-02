package org.nov0caina.sounder.online.migration

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.math.abs
import org.nov0caina.sounder.online.innertube.InnerTubeClient
import org.nov0caina.sounder.online.lyrics.LyricsSanitizer
import org.nov0caina.sounder.online.model.OnlineTrack
import org.nov0caina.sounder.util.SongMatcher

/**
 * Resolves [ImportedTrackCandidate] entries strictly to official `MUSIC_VIDEO_TYPE_ATV`
 * [OnlineTrack] items.
 *
 * Non-negotiable invariant:
 * - Direct `ytVideoId` fast-path is ONLY allowed when `isAtv == true` (confirmed ATV).
 * - Every search delegates to [InnerTubeClient.searchSongsLightweight] (which enforces
 *   `PARAMS_SONGS` + `InnerTubeParser.parseTrackItem` strict `MUSIC_VIDEO_TYPE_ATV` filtering).
 * - Any returned item with `isStudioTrack == false` is explicitly discarded as a defense-in-depth
 *   guard.
 */
class AtvTrackMatcher(
    private val searchAtvSongs: suspend (String) -> List<OnlineTrack>,
    private val verifyVideoIdAtv: (suspend (String) -> OnlineTrack?)? = null,
) {
    @Inject
    constructor(innerTubeClient: InnerTubeClient) : this(
        searchAtvSongs = { query -> innerTubeClient.searchSongsLightweightStrict(query) },
        verifyVideoIdAtv = { videoId -> innerTubeClient.verifyAtvTrackByVideoId(videoId) },
    )

    private val sessionCache = ConcurrentHashMap<String, TrackMatchResult>()

    data class TrackMatchResult(
        val candidate: ImportedTrackCandidate,
        val confidence: MatchConfidence,
        val matchedTrack: OnlineTrack?,
        val alternatives: List<OnlineTrack> = emptyList(),
        val reason: String? = null,
        val performedNetworkCall: Boolean = false,
    )

    data class ScoredCandidate(
        val track: OnlineTrack,
        val score: Int,
        val hasDurationConflict: Boolean,
    )

    fun clearSessionCache() {
        sessionCache.clear()
    }

    fun cacheSize(): Int = sessionCache.size

    suspend fun match(candidate: ImportedTrackCandidate): TrackMatchResult {
        // 1. Confirmed ATV fast-path (0 network searches)
        if (!candidate.ytVideoId.isNullOrBlank() && candidate.isAtv == true) {
            val resolvedArtwork = candidate.artworkUrl?.takeIf { it.isNotBlank() }
                ?: candidate.ytVideoId.takeIf { YT_VIDEO_ID_REGEX.matches(it) }
                    ?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
            val directTrack = OnlineTrack(
                id = candidate.ytVideoId,
                title = candidate.title,
                artist = candidate.artist,
                album = candidate.album,
                durationMs = candidate.durationMs ?: 0L,
                artworkUrl = resolvedArtwork,
                isStudioTrack = true,
            )
            return TrackMatchResult(
                candidate = candidate,
                confidence = MatchConfidence.HIGH,
                matchedTrack = directTrack,
                reason = "DIRECT_ATV",
                performedNetworkCall = false,
            )
        }

        // 2. Session deduplication cache across multiple playlists in the same migration job
        val cacheKey = buildCacheKey(candidate)
        if (cacheKey != null) {
            sessionCache[cacheKey]?.let { cached ->
                return cached.copy(candidate = candidate, performedNetworkCall = false)
            }
        }

        // 3. Unverified videoId (e.g., Google Takeout CSV) — accept ONLY if verified ATV
        if (!candidate.ytVideoId.isNullOrBlank() && candidate.isAtv == null && verifyVideoIdAtv != null) {
            val verified = verifyVideoIdAtv.invoke(candidate.ytVideoId)
            if (verified != null && verified.isStudioTrack) {
                val res = TrackMatchResult(
                    candidate = candidate,
                    confidence = MatchConfidence.HIGH,
                    matchedTrack = verified,
                    reason = "VERIFIED_ATV_ID",
                    performedNetworkCall = true,
                )
                if (cacheKey != null) sessionCache[cacheKey] = res
                return res
            }
        }

        if (candidate.title.isBlank()) {
            return TrackMatchResult(
                candidate = candidate,
                confidence = MatchConfidence.UNMATCHED,
                matchedTrack = null,
                reason = "ATV_NOT_FOUND",
                performedNetworkCall = false,
            )
        }

        // 4. Primary strict ATV-only search
        val primaryQuery = buildPrimaryQuery(candidate)
        val primaryResults = filterStrictAtv(searchAtvSongs(primaryQuery))
        val scoredMap = LinkedHashMap<String, ScoredCandidate>()
        for (track in primaryResults) {
            val scored = scoreCandidate(candidate, track)
            val prev = scoredMap[track.id]
            if (prev == null || scored.score > prev.score) {
                scoredMap[track.id] = scored
            }
        }

        var ranked = scoredMap.values.sortedByDescending { it.score }
        var best = ranked.firstOrNull()

        // 5. Secondary strict ATV-only fallback (ISRC or stripped base title + first artist)
        if (best == null || best.score < HIGH_CONFIDENCE_THRESHOLD || best.hasDurationConflict) {
            val fallbackQueries = buildFallbackQueries(candidate, primaryQuery)
            for (fallbackQuery in fallbackQueries) {
                val extra = filterStrictAtv(searchAtvSongs(fallbackQuery))
                for (track in extra) {
                    val scored = scoreCandidate(candidate, track)
                    val prev = scoredMap[track.id]
                    if (prev == null || scored.score > prev.score) {
                        scoredMap[track.id] = scored
                    }
                }
                ranked = scoredMap.values.sortedByDescending { it.score }
                best = ranked.firstOrNull()
                if (best != null && best.score >= HIGH_CONFIDENCE_THRESHOLD && !best.hasDurationConflict) {
                    break
                }
            }
        }

        // 6. Classify into HIGH / MEDIUM / UNMATCHED
        val result = when {
            best == null || best.score < MEDIUM_CONFIDENCE_THRESHOLD ->
                TrackMatchResult(
                    candidate = candidate,
                    confidence = MatchConfidence.UNMATCHED,
                    matchedTrack = null,
                    alternatives = ranked.take(MAX_ALTERNATIVES).map { it.track },
                    reason = if (candidate.isAtv == false) "OMV_UGC_NO_ATV" else "ATV_NOT_FOUND",
                    performedNetworkCall = true,
                )
            best.score >= HIGH_CONFIDENCE_THRESHOLD && !best.hasDurationConflict ->
                TrackMatchResult(
                    candidate = candidate,
                    confidence = MatchConfidence.HIGH,
                    matchedTrack = best.track,
                    alternatives = ranked.drop(1).take(MAX_ALTERNATIVES).map { it.track },
                    reason = if (candidate.isAtv == false) "UPGRADED_FROM_NON_ATV" else "MATCHED_ATV",
                    performedNetworkCall = true,
                )
            else ->
                TrackMatchResult(
                    candidate = candidate,
                    confidence = MatchConfidence.MEDIUM,
                    matchedTrack = best.track,
                    alternatives = ranked.drop(1).take(MAX_ALTERNATIVES).map { it.track },
                    reason = if (best.hasDurationConflict) "DURATION_MISMATCH" else "MEDIUM_CONFIDENCE",
                    performedNetworkCall = true,
                )
        }

        if (cacheKey != null) {
            sessionCache[cacheKey] = result
        }
        return result
    }

    companion object {
        internal const val HIGH_CONFIDENCE_THRESHOLD = 78
        internal const val MEDIUM_CONFIDENCE_THRESHOLD = 55
        private const val MAX_ALTERNATIVES = 3
        private val YT_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

        private val VERSION_MODIFIER_KEYWORDS = listOf(
            "remix", "live", "karaoke", "cover", "instrumental", "acoustic", "slowed", "sped up", "nightcore", "8d",
        )
        private val ARTIST_SPLIT_REGEX = Regex("""\s*(?:,|;|&|\bfeat\.?\b|\bft\.?\b|\bx\b)\s*""", RegexOption.IGNORE_CASE)
        private val EMBEDDED_TITLE_SEPARATORS = listOf(" - ", " – ", " — ")

        internal fun splitEmbeddedArtistTitle(rawTitle: String): Pair<String, String>? {
            val sep = EMBEDDED_TITLE_SEPARATORS.firstOrNull { rawTitle.contains(it) } ?: return null
            val parts = rawTitle.split(sep, limit = 2)
            val left = parts.getOrNull(0)?.trim().orEmpty()
            val right = parts.getOrNull(1)?.trim().orEmpty()
            if (left.isBlank() || right.isBlank()) return null
            return left to right
        }

        internal fun filterStrictAtv(candidates: List<OnlineTrack>): List<OnlineTrack> =
            candidates.filter { it.isStudioTrack && it.id.isNotBlank() }

        internal fun buildCacheKey(candidate: ImportedTrackCandidate): String? {
            val normT = SongMatcher.normalizeTitle(candidate.title)
            val normA = SongMatcher.normalizeArtist(candidate.artist)
            if (normT.isBlank() || normA.isBlank()) return null
            return "$normT|$normA"
        }

        internal fun buildPrimaryQuery(candidate: ImportedTrackCandidate): String {
            val cleanTitle = LyricsSanitizer.cleanTitle(candidate.title).trim().ifBlank { candidate.title.trim() }
            val primaryArtist = extractPrimaryArtist(candidate.artist)
            return if (primaryArtist.isNotBlank()) "$cleanTitle $primaryArtist" else cleanTitle
        }

        internal fun buildFallbackQueries(
            candidate: ImportedTrackCandidate,
            primaryQuery: String,
        ): List<String> {
            val queries = mutableListOf<String>()
            candidate.isrc?.trim()?.takeIf { it.isNotBlank() }?.let { isrc ->
                queries.add(isrc)
            }
            val strippedTitle = candidate.title
                .substringBefore(" (")
                .substringBefore(" [")
                .substringBefore(" - ")
                .trim()
            val firstArtist = extractPrimaryArtist(candidate.artist)
            val simplified = if (firstArtist.isNotBlank()) "$strippedTitle $firstArtist" else strippedTitle
            if (simplified.isNotBlank() && !simplified.equals(primaryQuery, ignoreCase = true)) {
                queries.add(simplified)
            }
            // Handle YouTube reuploader titles formatted as "Artist - Song Title".
            splitEmbeddedArtistTitle(candidate.title)?.let { (embeddedArtist, embeddedTitle) ->
                val cleanEmbeddedArtist = extractPrimaryArtist(embeddedArtist)
                val cleanEmbeddedTitle = LyricsSanitizer.cleanTitle(embeddedTitle).trim().ifBlank { embeddedTitle }
                val embeddedQuery = if (cleanEmbeddedArtist.isNotBlank()) {
                    "$cleanEmbeddedTitle $cleanEmbeddedArtist"
                } else {
                    cleanEmbeddedTitle
                }
                if (embeddedQuery.isNotBlank() && !embeddedQuery.equals(primaryQuery, ignoreCase = true)) {
                    queries.add(embeddedQuery)
                }
                if (cleanEmbeddedTitle.isNotBlank() && !cleanEmbeddedTitle.equals(primaryQuery, ignoreCase = true)) {
                    queries.add(cleanEmbeddedTitle)
                }
            }
            return queries.distinct()
        }

        internal fun extractPrimaryArtist(artistField: String): String {
            if (artistField.isBlank()) return ""
            return artistField.split(ARTIST_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
        }

        internal fun scoreCandidate(
            source: ImportedTrackCandidate,
            candidate: OnlineTrack,
        ): ScoredCandidate {
            var score = 0.0

            // 1. Title & Artist similarity (evaluating embedded "Artist - Title" split for UGC/OMV uploads)
            fun pairSimilarity(srcTitle: String, srcArtist: String): Double {
                val srcTitleNorm = SongMatcher.normalizeTitle(srcTitle)
                val candTitleNorm = SongMatcher.normalizeTitle(candidate.title)
                val titlePts = when {
                    srcTitleNorm.isNotEmpty() && srcTitleNorm == candTitleNorm -> 45.0
                    srcTitleNorm.isNotEmpty() && candTitleNorm.isNotEmpty() &&
                        (candTitleNorm.contains(srcTitleNorm) || srcTitleNorm.contains(candTitleNorm)) -> 34.0
                    else -> tokenOverlap(srcTitle, candidate.title) * 38.0
                }
                val srcArtistNorm = SongMatcher.normalizeArtist(srcArtist)
                val candArtistNorm = SongMatcher.normalizeArtist(candidate.artist)
                val srcPrimaryNorm = SongMatcher.normalizeArtist(extractPrimaryArtist(srcArtist))
                val candPrimaryNorm = SongMatcher.normalizeArtist(extractPrimaryArtist(candidate.artist))
                val artistPts = when {
                    srcArtistNorm.isNotEmpty() && srcArtistNorm == candArtistNorm -> 30.0
                    srcPrimaryNorm.isNotEmpty() && srcPrimaryNorm == candPrimaryNorm -> 27.0
                    srcArtistNorm.isNotEmpty() && candArtistNorm.isNotEmpty() &&
                        (candArtistNorm.contains(srcPrimaryNorm) || srcArtistNorm.contains(candPrimaryNorm)) -> 22.0
                    else -> tokenOverlap(srcArtist, candidate.artist) * 24.0
                }
                return titlePts + artistPts
            }

            val standardSim = pairSimilarity(source.title, source.artist)
            val embeddedSim = splitEmbeddedArtistTitle(source.title)?.let { (embArtist, embTitle) ->
                pairSimilarity(embTitle, embArtist)
            } ?: 0.0
            score += maxOf(standardSim, embeddedSim)

            // 3. Duration delta weighting (strongly rewards <=4s, strongly penalizes >15s)
            var hasDurationConflict = false
            val srcDur = source.durationMs ?: 0L
            val candDur = candidate.durationMs
            if (srcDur > 0L && candDur > 0L) {
                val delta = abs(srcDur - candDur)
                when {
                    delta <= 4_000L -> score += 20.0
                    delta <= 8_000L -> score += 10.0
                    delta <= 15_000L -> score += 0.0
                    else -> {
                        score -= 25.0
                        hasDurationConflict = true
                    }
                }
            }

            // 4. Album tie-breaker (up to 5 pts)
            val srcAlbumNorm = SongMatcher.normalizeTitle(source.album)
            val candAlbumNorm = SongMatcher.normalizeTitle(candidate.album)
            if (srcAlbumNorm.isNotEmpty() && candAlbumNorm.isNotEmpty()) {
                when {
                    srcAlbumNorm == candAlbumNorm -> score += 5.0
                    srcAlbumNorm.contains(candAlbumNorm) || candAlbumNorm.contains(srcAlbumNorm) -> score += 3.0
                }
            }

            // 5. Reject unintended remix/live/karaoke/cover/instrumental variants
            val srcLower = source.title.lowercase(Locale.ROOT)
            val candLower = candidate.title.lowercase(Locale.ROOT)
            val unexpectedModifier = VERSION_MODIFIER_KEYWORDS.any { kw ->
                candLower.contains(kw) && !srcLower.contains(kw)
            }
            if (unexpectedModifier) {
                score -= 20.0
            }

            val finalScore = score.toInt().coerceIn(0, 100)
            return ScoredCandidate(
                track = candidate,
                score = finalScore,
                hasDurationConflict = hasDurationConflict,
            )
        }

        private fun tokenOverlap(a: String, b: String): Double {
            val tokensA = tokenize(a)
            val tokensB = tokenize(b)
            if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
            val intersection = tokensA.intersect(tokensB).size
            val union = tokensA.union(tokensB).size
            return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
        }

        private fun tokenize(raw: String): Set<String> =
            raw.lowercase(Locale.ROOT)
                .replace(Regex("""[^a-z0-9\s]"""), " ")
                .split(Regex("""\s+"""))
                .filter { it.length >= 2 }
                .toSet()
    }
}
