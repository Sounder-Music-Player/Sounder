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
 * Unauthenticated Deezer public REST API extractor (`https://api.deezer.com`).
 * Supports full pagination for public playlists and public user profiles with zero WebView.
 */
@Singleton
class DeezerSourceExtractor(
    private val httpClient: OkHttpClient?,
    private val getJson: (suspend (String) -> String?)? = null,
) : ExternalSourceExtractor {

    @Inject
    constructor(httpClient: OkHttpClient) : this(httpClient, null)

    override suspend fun extractProfilePlaylists(link: ResolvedExternalLink): List<ImportedPlaylistPreview> {
        val userId = link.targetId?.takeIf { it.isNotBlank() }
            ?: throw MigrationExtractionException("Missing Deezer user ID")
        val results = mutableListOf<ImportedPlaylistPreview>()
        val seenIds = HashSet<String>()
        var nextUrl: String? = "$API_BASE/user/$userId/playlists?limit=$PAGE_SIZE"
        var pages = 0

        while (!nextUrl.isNullOrBlank() && pages < MAX_PAGES) {
            pages++
            val body = fetchJson(nextUrl)
                ?: if (pages == 1) throw MigrationExtractionException("Could not load Deezer profile") else break
            val parsed = parseUserPlaylistsPage(body)
            for (preview in parsed.first) {
                if (seenIds.add(preview.sourceId)) {
                    results.add(preview)
                }
            }
            nextUrl = parsed.second
        }
        return results
    }

    override suspend fun extractPlaylist(link: ResolvedExternalLink): ImportedPlaylistPayload {
        val playlistId = link.targetId?.takeIf { it.isNotBlank() }
            ?: throw MigrationExtractionException("Missing Deezer playlist ID")

        val metaJson = fetchJson("$API_BASE/playlist/$playlistId")
            ?: throw MigrationExtractionException("Could not load Deezer playlist")
        val meta = parsePlaylistMetadata(metaJson)

        val tracks = mutableListOf<ImportedTrackCandidate>()
        if (meta.initialTracks.isNotEmpty() && meta.nextTracksUrl.isNullOrBlank()) {
            tracks.addAll(meta.initialTracks)
        } else {
            val seenInitial = meta.initialTracks.size
            tracks.addAll(meta.initialTracks)
            var nextUrl: String? = meta.nextTracksUrl ?: "$API_BASE/playlist/$playlistId/tracks?index=$seenInitial&limit=$PAGE_SIZE"
            var pages = 0
            while (!nextUrl.isNullOrBlank() && pages < MAX_PAGES && tracks.size < MAX_TRACKS) {
                pages++
                val body = fetchJson(nextUrl) ?: break
                val page = parseTracksPage(body, startPosition = tracks.size)
                if (page.first.isEmpty()) break
                tracks.addAll(page.first)
                nextUrl = page.second
            }
        }

        val truncatedByLimit = tracks.size > MAX_TRACKS ||
            (tracks.size >= MAX_TRACKS && meta.expectedTrackCount != null && meta.expectedTrackCount > MAX_TRACKS)
        val cappedTracks = if (tracks.size > MAX_TRACKS) tracks.take(MAX_TRACKS) else tracks
        val partial =
            when {
                truncatedByLimit -> PartialExtractionReason.TRACK_LIMIT_5000
                meta.expectedTrackCount != null && cappedTracks.size < meta.expectedTrackCount && cappedTracks.isNotEmpty() ->
                    PartialExtractionReason.NETWORK_TRUNCATED
                else -> null
            }

        return ImportedPlaylistPayload(
            title = meta.title,
            sourceProvider = MigrationProvider.DEEZER,
            sourceUrl = link.canonicalUrl,
            coverUrl = meta.coverUrl,
            tracks = cappedTracks.mapIndexed { index, track -> track.copy(position = index) },
            partialWarning = partial,
            sourceKey = ExternalLinkRouter.buildSourceKey(MigrationProvider.DEEZER, playlistId),
        )
    }

    private suspend fun fetchJson(url: String): String? {
        getJson?.let { fetcher -> return fetcher(url) }
        val client = httpClient ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        L.w("Deezer API returned HTTP %d for %s", response.code, url)
                        null
                    } else {
                        response.body?.string()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w(e, "Deezer API request failed for %s", url)
                null
            }
        }
    }

    internal data class DeezerPlaylistMeta(
        val title: String,
        val coverUrl: String?,
        val expectedTrackCount: Int?,
        val initialTracks: List<ImportedTrackCandidate>,
        val nextTracksUrl: String?,
    )

    companion object {
        internal const val API_BASE = "https://api.deezer.com"
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 50
        private const val MAX_TRACKS = 5_000

        internal fun parsePlaylistMetadata(jsonString: String): DeezerPlaylistMeta {
            val root = JSONObject(jsonString)
            if (root.has("error")) {
                val message = root.optJSONObject("error")?.optString("message").orEmpty()
                throw MigrationExtractionException(message.ifBlank { "Deezer playlist unavailable or private" })
            }
            val title = root.optString("title").trim().ifBlank { "Deezer Playlist" }
            val coverUrl = listOf("picture_xl", "picture_big", "picture_medium", "picture")
                .firstNotNullOfOrNull { key -> root.optString(key).takeIf { it.isNotBlank() && it != "null" } }
            val nbTracks = if (root.has("nb_tracks")) root.optInt("nb_tracks") else null
            val tracksObj = root.optJSONObject("tracks")
            val (initialTracks, nextUrl) =
                if (tracksObj != null) {
                    parseTracksPage(tracksObj.toString(), startPosition = 0)
                } else {
                    emptyList<ImportedTrackCandidate>() to null
                }
            return DeezerPlaylistMeta(
                title = title,
                coverUrl = coverUrl,
                expectedTrackCount = nbTracks,
                initialTracks = initialTracks,
                nextTracksUrl = nextUrl,
            )
        }

        internal fun parseTracksPage(
            jsonString: String,
            startPosition: Int = 0,
        ): Pair<List<ImportedTrackCandidate>, String?> {
            val root = JSONObject(jsonString)
            if (root.has("error")) return emptyList<ImportedTrackCandidate>() to null
            val data = root.optJSONArray("data") ?: return emptyList<ImportedTrackCandidate>() to null
            val tracks = mutableListOf<ImportedTrackCandidate>()
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val title = item.optString("title").trim()
                val artist = item.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                if (title.isBlank() || artist.isBlank()) continue
                val album = item.optJSONObject("album")?.optString("title")?.trim().takeIf { !it.isNullOrBlank() }
                val durationSec = item.optLong("duration", 0L)
                val durationMs = if (durationSec > 0L) durationSec * 1000L else null
                val isrc = item.optString("isrc").trim().takeIf { it.isNotBlank() && it != "null" }
                tracks.add(
                    ImportedTrackCandidate(
                        position = startPosition + tracks.size,
                        title = title,
                        artist = artist,
                        album = album,
                        durationMs = durationMs,
                        isrc = isrc,
                    )
                )
            }
            val nextUrl = root.optString("next").trim().takeIf { it.isNotBlank() && it != "null" }
            return tracks to nextUrl
        }

        internal fun parseUserPlaylistsPage(
            jsonString: String,
        ): Pair<List<ImportedPlaylistPreview>, String?> {
            val root = JSONObject(jsonString)
            if (root.has("error")) {
                val message = root.optJSONObject("error")?.optString("message").orEmpty()
                throw MigrationExtractionException(message.ifBlank { "Deezer profile unavailable or private" })
            }
            val data = root.optJSONArray("data") ?: return emptyList<ImportedPlaylistPreview>() to null
            val playlists = mutableListOf<ImportedPlaylistPreview>()
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                if (item.has("public") && !item.optBoolean("public", true)) continue
                val id = item.optString("id").trim()
                val title = item.optString("title").trim()
                if (id.isBlank() || title.isBlank()) continue
                val nbTracks = if (item.has("nb_tracks")) item.optInt("nb_tracks") else null
                val coverUrl = listOf("picture_big", "picture_medium", "picture")
                    .firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                val sourceUrl = item.optString("link").trim().ifBlank { "https://www.deezer.com/playlist/$id" }
                playlists.add(
                    ImportedPlaylistPreview(
                        sourceId = id,
                        title = title,
                        trackCount = nbTracks,
                        coverUrl = coverUrl,
                        sourceUrl = sourceUrl,
                        provider = MigrationProvider.DEEZER,
                    )
                )
            }
            val nextUrl = root.optString("next").trim().takeIf { it.isNotBlank() && it != "null" }
            return playlists to nextUrl
        }
    }
}
