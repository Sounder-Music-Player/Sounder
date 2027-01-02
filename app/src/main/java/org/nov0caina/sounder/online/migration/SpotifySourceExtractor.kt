package org.nov0caina.sounder.online.migration

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber as L

/**
 * Tiered Spotify public extractor (zero login, zero server):
 * - Tier 1: Fast HTTP embed parser (`open.spotify.com/embed/playlist/{id}` `__NEXT_DATA__`),
 *   handling playlists up to 100 tracks with zero WebView overhead.
 * - Tier 2: Controlled on-device WebView fallback invoked lazily ONLY when Tier 1 hits the
 *   100-track embed cap or when inspecting a public Spotify user profile (`/user/{id}`).
 */
@Singleton
class SpotifySourceExtractor(
    private val httpClient: OkHttpClient?,
    private val webViewPlaylistFallback: (suspend (String) -> SpotifyWebViewFallback.WebViewPlaylistResult)? = null,
    private val webViewProfileFallback: (suspend (String) -> SpotifyWebViewFallback.WebViewProfileResult)? = null,
    private val httpGet: (suspend (String) -> String?)? = null,
) : ExternalSourceExtractor {

    @Inject
    constructor(
        httpClient: OkHttpClient,
        webViewFallback: SpotifyWebViewFallback,
    ) : this(
        httpClient = httpClient,
        webViewPlaylistFallback = webViewFallback::extractPlaylist,
        webViewProfileFallback = webViewFallback::extractProfilePlaylists,
        httpGet = null,
    )

    override suspend fun extractProfilePlaylists(link: ResolvedExternalLink): List<ImportedPlaylistPreview> {
        val userId = link.targetId?.takeIf { it.isNotBlank() }
            ?: throw MigrationExtractionException("Missing Spotify user ID")
        val profileUrl = "https://open.spotify.com/user/$userId"
        val fallback = webViewProfileFallback
            ?: throw MigrationExtractionException("Spotify profile fallback unavailable")
        val result = fallback(profileUrl)
        if (result.playlists.isEmpty() && result.blockedByLoginOrChallenge) {
            throw MigrationExtractionException("Spotify requested login or a challenge for this profile. Try importing a playlist link or CSV export instead.")
        }
        return result.playlists
    }

    override suspend fun extractPlaylist(link: ResolvedExternalLink): ImportedPlaylistPayload {
        val playlistId = link.targetId?.takeIf { it.isNotBlank() }
            ?: throw MigrationExtractionException("Missing Spotify playlist ID")
        val embedUrl = "https://open.spotify.com/embed/playlist/$playlistId"
        val webUrl = "https://open.spotify.com/playlist/$playlistId"

        val sourceKey = ExternalLinkRouter.buildSourceKey(MigrationProvider.SPOTIFY, playlistId)
        val embedHtml = fetchHtml(embedUrl)
        val tier1 = if (!embedHtml.isNullOrBlank()) parseEmbedNextData(embedHtml) else null

        if (tier1 != null && tier1.tracks.size in 1 until EMBED_TRACK_CAP) {
            return ImportedPlaylistPayload(
                title = tier1.title ?: "Spotify Playlist",
                sourceProvider = MigrationProvider.SPOTIFY,
                sourceUrl = webUrl,
                coverUrl = tier1.coverUrl,
                tracks = tier1.tracks,
                partialWarning = null,
                sourceKey = sourceKey,
            )
        }

        // Hit the 100-track embed cap (or Tier 1 returned empty): attempt lazy Tier 2 WebView.
        val tier2 = webViewPlaylistFallback?.invoke(webUrl)
        if (tier2 != null && tier2.tracks.size > (tier1?.tracks?.size ?: 0)) {
            val partial =
                if (tier2.blockedByLoginOrChallenge) {
                    PartialExtractionReason.SPOTIFY_LOGIN_OR_CHALLENGE
                } else {
                    null
                }
            return ImportedPlaylistPayload(
                title = tier2.title ?: tier1?.title ?: "Spotify Playlist",
                sourceProvider = MigrationProvider.SPOTIFY,
                sourceUrl = webUrl,
                coverUrl = tier2.coverUrl ?: tier1?.coverUrl,
                tracks = tier2.tracks.mapIndexed { index, track -> track.copy(position = index) },
                partialWarning = partial,
                sourceKey = sourceKey,
            )
        }

        if (tier1 != null && tier1.tracks.isNotEmpty()) {
            val reason =
                if (tier2?.blockedByLoginOrChallenge == true) {
                    PartialExtractionReason.SPOTIFY_LOGIN_OR_CHALLENGE
                } else {
                    PartialExtractionReason.SPOTIFY_EMBED_CAP_100
                }
            return ImportedPlaylistPayload(
                title = tier1.title ?: "Spotify Playlist",
                sourceProvider = MigrationProvider.SPOTIFY,
                sourceUrl = webUrl,
                coverUrl = tier1.coverUrl,
                tracks = tier1.tracks,
                partialWarning = reason,
                sourceKey = sourceKey,
            )
        }

        if (tier2?.blockedByLoginOrChallenge == true) {
            throw MigrationExtractionException("Spotify requested login or a challenge. Use the CSV import fallback instead.")
        }
        throw MigrationExtractionException("Could not extract tracks from Spotify playlist")
    }

    private suspend fun fetchHtml(url: String): String? {
        httpGet?.let { fetcher -> return fetcher(url) }
        val client = httpClient ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", ExternalLinkRouter.DESKTOP_USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        L.w("Spotify embed returned HTTP %d for %s", response.code, url)
                        null
                    } else {
                        response.body?.string()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w(e, "Spotify embed fetch failed for %s", url)
                null
            }
        }
    }

    internal data class EmbedPlaylistData(
        val title: String?,
        val coverUrl: String?,
        val tracks: List<ImportedTrackCandidate>,
    )

    companion object {
        internal const val EMBED_TRACK_CAP = 100

        private val NEXT_DATA_REGEX = Regex(
            """<script[^>]*id=["']__NEXT_DATA__["'][^>]*type=["']application/json["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val NEXT_DATA_ALT_REGEX = Regex(
            """<script[^>]*type=["']application/json["'][^>]*id=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

        internal fun parseEmbedNextData(html: String): EmbedPlaylistData? {
            val jsonText = NEXT_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?: NEXT_DATA_ALT_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?: return null
            return try {
                val root = JSONObject(jsonText)
                val entity = root.optJSONObject("props")
                    ?.optJSONObject("pageProps")
                    ?.optJSONObject("state")
                    ?.optJSONObject("data")
                    ?.optJSONObject("entity")
                    ?: return null
                val title = entity.optString("name").trim().takeIf { it.isNotBlank() }
                    ?: entity.optString("title").trim().takeIf { it.isNotBlank() }
                val coverUrl = entity.optJSONObject("coverArt")
                    ?.optJSONArray("sources")
                    ?.let { sources ->
                        var bestUrl: String? = null
                        var bestWidth = -1
                        for (i in 0 until sources.length()) {
                            val src = sources.optJSONObject(i) ?: continue
                            val u = src.optString("url").takeIf { it.isNotBlank() } ?: continue
                            val w = src.optInt("width", 0)
                            if (w >= bestWidth) {
                                bestWidth = w
                                bestUrl = u
                            }
                        }
                        bestUrl
                    }
                val trackList = entity.optJSONArray("trackList") ?: return EmbedPlaylistData(title, coverUrl, emptyList())
                val tracks = mutableListOf<ImportedTrackCandidate>()
                for (i in 0 until trackList.length()) {
                    val item = trackList.optJSONObject(i) ?: continue
                    val trackTitle = item.optString("title").trim()
                    val artist = item.optString("subtitle").replace('\u00A0', ' ').trim()
                    if (trackTitle.isBlank() || artist.isBlank()) continue
                    val durationMs = item.optLong("duration", 0L).takeIf { it > 0L }
                    tracks.add(
                        ImportedTrackCandidate(
                            position = tracks.size,
                            title = trackTitle,
                            artist = artist,
                            durationMs = durationMs,
                        )
                    )
                }
                EmbedPlaylistData(title = title, coverUrl = coverUrl, tracks = tracks)
            } catch (e: Exception) {
                L.w(e, "Failed to parse Spotify embed __NEXT_DATA__")
                null
            }
        }
    }
}
