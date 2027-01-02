package org.nov0caina.sounder.online.migration

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber as L

/**
 * HTTP-only Apple Music public playlist extractor (zero WebView).
 *
 * Strategy:
 * 1. Fetch public playlist HTML and parse `<script id="serialized-server-data">`.
 * 2. Extract and cache Apple's public web JWT from the main JS bundle.
 * 3. Paginate `amp-api.music.apple.com/v1/catalog/{storefront}/playlists/{id}/tracks` to collect
 *    complete track metadata including exact `durationInMillis` and `isrc`.
 * 4. If JWT extraction/refresh fails while SSR tracks are present, return them with
 *    [PartialExtractionReason.APPLE_JWT_UNAVAILABLE].
 *
 * Apple Music user profiles (`/profile/...`) cannot be enumerated without signing in and are
 * rejected immediately with [UnsupportedProfileException].
 */
@Singleton
class AppleMusicSourceExtractor(
    private val httpClient: OkHttpClient?,
    private val tokenCache: TokenCache = InMemoryTokenCache(),
    private val httpGet: (suspend (url: String, headers: Map<String, String>) -> HttpTextResponse)? = null,
) : ExternalSourceExtractor {

    @Inject
    constructor(
        httpClient: OkHttpClient,
        @ApplicationContext context: Context,
    ) : this(
        httpClient = httpClient,
        tokenCache = SharedPrefsTokenCache(context),
        httpGet = null,
    )

    data class HttpTextResponse(val code: Int, val body: String?)

    interface TokenCache {
        fun get(): String?
        fun put(token: String)
        fun clear()
    }

    class InMemoryTokenCache : TokenCache {
        @Volatile private var cached: String? = null
        override fun get(): String? = cached
        override fun put(token: String) { cached = token }
        override fun clear() { cached = null }
    }

    private class SharedPrefsTokenCache(context: Context) : TokenCache {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        override fun get(): String? = prefs.getString(KEY_JWT, null)?.takeIf { it.isNotBlank() }
        override fun put(token: String) { prefs.edit().putString(KEY_JWT, token).apply() }
        override fun clear() { prefs.edit().remove(KEY_JWT).apply() }
    }

    override suspend fun extractProfilePlaylists(link: ResolvedExternalLink): List<ImportedPlaylistPreview> {
        throw UnsupportedProfileException(
            provider = MigrationProvider.APPLE_MUSIC,
            message = "Apple Music user profiles require signing in and cannot be read automatically. Share individual public playlist links instead.",
        )
    }

    override suspend fun extractPlaylist(link: ResolvedExternalLink): ImportedPlaylistPayload {
        if (link.targetType == TargetType.UNSUPPORTED_PROFILE) {
            extractProfilePlaylists(link)
        }
        val playlistId = link.targetId?.takeIf { it.isNotBlank() }
            ?: throw MigrationExtractionException("Missing Apple Music playlist ID")
        val storefront = link.storefront?.lowercase()?.takeIf { it.isNotBlank() } ?: "us"
        val pageUrl = link.canonicalUrl.ifBlank { "https://music.apple.com/$storefront/playlist/x/$playlistId" }

        val htmlResponse = executeGet(
            url = pageUrl,
            headers = mapOf(
                "User-Agent" to ExternalLinkRouter.DESKTOP_USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml",
            ),
        )
        val html = htmlResponse.body.orEmpty()
        val ssr = if (htmlResponse.code in 200..299 && html.isNotBlank()) {
            parseSerializedServerData(html)
        } else {
            SsrPlaylistData()
        }

        val resolvedId = ssr.playlistId ?: playlistId
        var token = tokenCache.get() ?: if (html.isNotBlank()) fetchPublicWebJwt(html) else null
        var jwtFailed = token.isNullOrBlank()
        var ampTracks = emptyList<ImportedTrackCandidate>()
        var ampTitle: String? = null
        var ampCover: String? = null
        var ampHasMore = false

        if (!token.isNullOrBlank()) {
            val firstResult = fetchAmpPlaylistTracks(storefront, resolvedId, token)
            if (firstResult == null && html.isNotBlank()) {
                // Token may have expired: clear cache, refresh once, retry.
                tokenCache.clear()
                token = fetchPublicWebJwt(html)
                if (!token.isNullOrBlank()) {
                    val retried = fetchAmpPlaylistTracks(storefront, resolvedId, token)
                    if (retried != null) {
                        ampTitle = retried.title
                        ampCover = retried.coverUrl
                        ampTracks = retried.tracks
                        ampHasMore = retried.hasMore
                    } else {
                        jwtFailed = true
                    }
                } else {
                    jwtFailed = true
                }
            } else if (firstResult != null) {
                ampTitle = firstResult.title
                ampCover = firstResult.coverUrl
                ampTracks = firstResult.tracks
                ampHasMore = firstResult.hasMore
            } else {
                jwtFailed = true
            }
        }

        val hitTrackLimit = ampTracks.size > MAX_TRACKS || (ampTracks.size == MAX_TRACKS && ampHasMore)
        val finalTracksRaw = when {
            ampTracks.isNotEmpty() -> ampTracks
            ssr.tracks.isNotEmpty() -> ssr.tracks
            else -> throw MigrationExtractionException("Could not extract tracks from Apple Music playlist")
        }
        val finalTracks = if (finalTracksRaw.size > MAX_TRACKS) finalTracksRaw.take(MAX_TRACKS) else finalTracksRaw

        val partialReason = when {
            hitTrackLimit || finalTracksRaw.size > MAX_TRACKS -> PartialExtractionReason.TRACK_LIMIT_5000
            ampTracks.isEmpty() && jwtFailed && ssr.tracks.isNotEmpty() &&
                (ssr.hasMoreTracks || (ssr.expectedCount != null && ssr.tracks.size < ssr.expectedCount)) ->
                PartialExtractionReason.APPLE_JWT_UNAVAILABLE
            ampTracks.isEmpty() && jwtFailed && ssr.tracks.isNotEmpty() ->
                PartialExtractionReason.APPLE_JWT_UNAVAILABLE
            else -> null
        }

        return ImportedPlaylistPayload(
            title = (ampTitle ?: ssr.title)?.ifBlank { null } ?: "Apple Music Playlist",
            sourceProvider = MigrationProvider.APPLE_MUSIC,
            sourceUrl = pageUrl,
            coverUrl = ampCover ?: ssr.coverUrl,
            tracks = finalTracks.mapIndexed { index, track -> track.copy(position = index) },
            partialWarning = partialReason,
            sourceKey = ExternalLinkRouter.buildSourceKey(MigrationProvider.APPLE_MUSIC, resolvedId),
        )
    }

    private suspend fun fetchPublicWebJwt(html: String): String? {
        val bundlePath = extractMainJsBundlePath(html) ?: return null
        val bundleUrl = if (bundlePath.startsWith("http")) bundlePath else "https://music.apple.com$bundlePath"
        val jsResp = executeGet(
            url = bundleUrl,
            headers = mapOf("User-Agent" to ExternalLinkRouter.DESKTOP_USER_AGENT),
        )
        if (jsResp.code !in 200..299 || jsResp.body.isNullOrBlank()) return null
        val jwt = extractJwtFromJsBundle(jsResp.body) ?: return null
        tokenCache.put(jwt)
        return jwt
    }

    private data class AmpFetchResult(
        val title: String?,
        val coverUrl: String?,
        val tracks: List<ImportedTrackCandidate>,
        val hasMore: Boolean = false,
    )

    private suspend fun fetchAmpPlaylistTracks(
        storefront: String,
        playlistId: String,
        jwt: String,
    ): AmpFetchResult? {
        val headers = mapOf(
            "Authorization" to "Bearer $jwt",
            "Origin" to "https://music.apple.com",
            "Referer" to "https://music.apple.com/",
            "User-Agent" to ExternalLinkRouter.DESKTOP_USER_AGENT,
        )
        val initialResp = executeGet(
            url = "$AMP_API_BASE/v1/catalog/$storefront/playlists/$playlistId?include=tracks",
            headers = headers,
        )
        if (initialResp.code == 401 || initialResp.code == 403 || initialResp.code !in 200..299) {
            return null
        }
        val body = initialResp.body ?: return null
        val firstPage = parseAmpPlaylistResponse(body)
        val tracks = mutableListOf<ImportedTrackCandidate>()
        tracks.addAll(firstPage.tracks)

        var nextPath = firstPage.nextPath
        var pages = 0
        while (!nextPath.isNullOrBlank() && pages < MAX_PAGES && tracks.size < MAX_TRACKS) {
            pages++
            val nextUrl = if (nextPath.startsWith("http")) nextPath else "$AMP_API_BASE$nextPath"
            val pageResp = executeGet(nextUrl, headers)
            if (pageResp.code !in 200..299 || pageResp.body.isNullOrBlank()) break
            val parsedPage = parseAmpTracksPage(pageResp.body, startPosition = tracks.size)
            if (parsedPage.first.isEmpty()) break
            tracks.addAll(parsedPage.first)
            nextPath = parsedPage.second
        }

        return AmpFetchResult(
            title = firstPage.title,
            coverUrl = firstPage.coverUrl,
            tracks = tracks,
            hasMore = !nextPath.isNullOrBlank(),
        )
    }

    private suspend fun executeGet(url: String, headers: Map<String, String>): HttpTextResponse {
        httpGet?.let { fetcher -> return fetcher(url, headers) }
        val client = httpClient ?: return HttpTextResponse(0, null)
        return withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(url).get()
                for ((k, v) in headers) builder.header(k, v)
                client.newCall(builder.build()).execute().use { response ->
                    HttpTextResponse(response.code, response.body?.string())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w(e, "Apple Music HTTP request failed for %s", url)
                HttpTextResponse(0, null)
            }
        }
    }

    internal data class SsrPlaylistData(
        val playlistId: String? = null,
        val title: String? = null,
        val coverUrl: String? = null,
        val tracks: List<ImportedTrackCandidate> = emptyList(),
        val expectedCount: Int? = null,
        val hasMoreTracks: Boolean = false,
    )

    internal data class AmpPlaylistPage(
        val title: String?,
        val coverUrl: String?,
        val tracks: List<ImportedTrackCandidate>,
        val nextPath: String?,
    )

    companion object {
        internal const val AMP_API_BASE = "https://amp-api.music.apple.com"
        private const val PREFS_NAME = "sounder_apple_music_migration"
        private const val KEY_JWT = "public_web_jwt"
        private const val MAX_PAGES = 50
        private const val MAX_TRACKS = 5_000

        private val SERIALIZED_DATA_REGEX = Regex(
            """<script[^>]*id=["']serialized-server-data["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val JS_BUNDLE_REGEX = Regex(
            """["'](/assets/index[^"']+\.js)["']""",
            RegexOption.IGNORE_CASE,
        )
        private val JWT_REGEX = Regex("""eyJhbGciOiJFUzI1Ni[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+""")

        internal fun extractMainJsBundlePath(html: String): String? =
            JS_BUNDLE_REGEX.find(html)?.groupValues?.getOrNull(1)

        internal fun extractJwtFromJsBundle(jsText: String): String? =
            JWT_REGEX.find(jsText)?.value

        internal fun formatArtworkTemplate(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return url.replace("{w}", "600")
                .replace("{h}", "600")
                .replace("{f}", "jpg")
                .replace("{c}", "bb")
        }

        internal fun parseSerializedServerData(html: String): SsrPlaylistData {
            val rawJson = SERIALIZED_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?: return SsrPlaylistData()
            return try {
                val root = if (rawJson.startsWith("[")) {
                    JSONArray(rawJson).optJSONObject(0) ?: return SsrPlaylistData()
                } else {
                    JSONObject(rawJson)
                }
                val tracks = mutableListOf<ImportedTrackCandidate>()
                var title: String? = null
                var coverUrl: String? = null
                var playlistId: String? = null
                var expectedCount: Int? = null
                var hasMore = false

                fun walkSections(node: Any?) {
                    when (node) {
                        is JSONObject -> {
                            val itemKind = node.optString("itemKind")
                            val header = node.optJSONObject("header")
                            if (header != null && title == null) {
                                header.optString("title").takeIf { it.isNotBlank() }?.let { title = it }
                            }
                            if (playlistId == null) {
                                val contentDescriptor = node.optJSONObject("contentDescriptor")
                                val id = contentDescriptor?.optString("identifiers")
                                    ?.takeIf { it.startsWith("pl.") }
                                    ?: node.optJSONObject("contentDescriptor")
                                        ?.optJSONObject("identifiers")
                                        ?.optString("storeAdamID")
                                        ?.takeIf { it.startsWith("pl.") }
                                if (id != null) playlistId = id
                            }
                            if (coverUrl == null) {
                                val art = node.optJSONObject("artwork")
                                    ?.optJSONObject("dictionary")
                                    ?.optString("url")
                                    ?: node.optJSONObject("artwork")?.optString("url")
                                if (!art.isNullOrBlank()) coverUrl = formatArtworkTemplate(art)
                            }
                            if (node.has("trackCount") && expectedCount == null) {
                                val c = node.optInt("trackCount", -1)
                                if (c > 0) expectedCount = c
                            }
                            if (node.has("next") && !node.optString("next").isNullOrBlank()) {
                                hasMore = true
                            }
                            if (itemKind == "trackLockup" || (node.has("artistName") && node.has("title"))) {
                                val t = node.optString("title").trim()
                                val a = node.optString("artistName").trim()
                                if (t.isNotBlank() && a.isNotBlank()) {
                                    val album = node.optString("tertiaryTitle").trim().takeIf { it.isNotBlank() }
                                        ?: node.optString("albumName").trim().takeIf { it.isNotBlank() }
                                    val dur = node.optLong("duration", 0L).takeIf { it > 0L }
                                        ?: node.optLong("durationInMillis", 0L).takeIf { it > 0L }
                                    val isrc = node.optString("isrc").trim().takeIf { it.isNotBlank() && it != "null" }
                                    tracks.add(
                                        ImportedTrackCandidate(
                                            position = tracks.size,
                                            title = t,
                                            artist = a,
                                            album = album,
                                            durationMs = dur,
                                            isrc = isrc,
                                        )
                                    )
                                }
                                return
                            }
                            val keys = node.keys()
                            while (keys.hasNext()) {
                                walkSections(node.opt(keys.next()))
                            }
                        }
                        is JSONArray -> {
                            for (i in 0 until node.length()) {
                                walkSections(node.opt(i))
                            }
                        }
                    }
                }

                // Prefer SEO metadata when present
                val seoTitle = root.optJSONObject("data")?.optJSONObject("seoData")?.optString("pageTitle")
                if (!seoTitle.isNullOrBlank()) {
                    title = seoTitle.substringBefore(" - ").substringBefore(" on Apple Music").trim()
                }
                walkSections(root)
                SsrPlaylistData(
                    playlistId = playlistId,
                    title = title,
                    coverUrl = coverUrl,
                    tracks = tracks,
                    expectedCount = expectedCount,
                    hasMoreTracks = hasMore,
                )
            } catch (e: Exception) {
                L.w(e, "Failed to parse Apple Music serialized-server-data")
                SsrPlaylistData()
            }
        }

        internal fun parseAmpPlaylistResponse(jsonString: String): AmpPlaylistPage {
            val root = JSONObject(jsonString)
            val dataItem = root.optJSONArray("data")?.optJSONObject(0)
                ?: return AmpPlaylistPage(null, null, emptyList(), null)
            val attrs = dataItem.optJSONObject("attributes")
            val title = attrs?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
            val coverTemplate = attrs?.optJSONObject("artwork")?.optString("url")
            val tracksNode = dataItem.optJSONObject("relationships")?.optJSONObject("tracks")
                ?: return AmpPlaylistPage(title, formatArtworkTemplate(coverTemplate), emptyList(), null)
            val (tracks, nextPath) = parseAmpTracksPage(tracksNode.toString(), startPosition = 0)
            return AmpPlaylistPage(
                title = title,
                coverUrl = formatArtworkTemplate(coverTemplate),
                tracks = tracks,
                nextPath = nextPath,
            )
        }

        internal fun parseAmpTracksPage(
            jsonString: String,
            startPosition: Int = 0,
        ): Pair<List<ImportedTrackCandidate>, String?> {
            val root = JSONObject(jsonString)
            val data = root.optJSONArray("data") ?: return emptyList<ImportedTrackCandidate>() to null
            val tracks = mutableListOf<ImportedTrackCandidate>()
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val attrs = item.optJSONObject("attributes") ?: continue
                val title = attrs.optString("name").trim()
                val artist = attrs.optString("artistName").trim()
                if (title.isBlank() || artist.isBlank()) continue
                val album = attrs.optString("albumName").trim().takeIf { it.isNotBlank() }
                val durationMs = attrs.optLong("durationInMillis", 0L).takeIf { it > 0L }
                val isrc = attrs.optString("isrc").trim().takeIf { it.isNotBlank() && it != "null" }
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
            val nextPath = root.optString("next").trim().takeIf { it.isNotBlank() && it != "null" }
            return tracks to nextPath
        }
    }
}
