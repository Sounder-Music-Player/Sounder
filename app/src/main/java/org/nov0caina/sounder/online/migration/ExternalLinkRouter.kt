package org.nov0caina.sounder.online.migration

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber as L

/**
 * Extracts URLs from raw or shared text, follows redirects for shortened music links, and
 * classifies canonical URLs by [MigrationProvider] and [TargetType].
 */
@Singleton
open class ExternalLinkRouter(
    private val httpClient: OkHttpClient?,
    private val redirectResolver: (suspend (String) -> String)? = null,
) {
    @Inject
    constructor(httpClient: OkHttpClient) : this(httpClient, null)

    suspend fun resolve(rawInput: String): ResolvedExternalLink {
        val extracted = extractFirstUrl(rawInput)
            ?: return ResolvedExternalLink(
                originalUrl = rawInput.trim(),
                canonicalUrl = rawInput.trim(),
                provider = MigrationProvider.UNSUPPORTED,
                targetType = TargetType.INVALID,
            )

        val canonical =
            if (isShortLink(extracted)) {
                resolveRedirects(extracted)
            } else {
                extracted
            }

        return classify(originalUrl = extracted, canonicalUrl = canonical)
    }

    fun classify(originalUrl: String, canonicalUrl: String = originalUrl): ResolvedExternalLink {
        val uri = parseUri(canonicalUrl)
            ?: return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.UNSUPPORTED,
                targetType = TargetType.INVALID,
            )

        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: ""
        val path = uri.rawPath.orEmpty()
        val segments = path.split('/').filter { it.isNotBlank() }.map { urlDecode(it) }
        val query = parseQueryParams(uri.rawQuery)

        // Excluded providers (v1)
        if (isAmazonMusicHost(host)) {
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.UNSUPPORTED,
                targetType = TargetType.UNSUPPORTED_PROVIDER,
                providerLabel = "Amazon Music",
            )
        }
        if (isTidalHost(host)) {
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.UNSUPPORTED,
                targetType = TargetType.UNSUPPORTED_PROVIDER,
                providerLabel = "Tidal",
            )
        }

        // YouTube Music / YouTube
        if (isYouTubeHost(host)) {
            val listId = query["list"]?.trim().takeIf { !it.isNullOrBlank() }
            if (listId != null) {
                if (listId.equals("LM", ignoreCase = true) ||
                    listId.equals("WL", ignoreCase = true) ||
                    listId.equals("LL", ignoreCase = true)
                ) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.YOUTUBE_MUSIC,
                        targetType = TargetType.PRIVATE_PLAYLIST,
                        targetId = listId,
                    )
                }
                if (listId.startsWith("RD", ignoreCase = true) && !listId.startsWith("RDCLAK", ignoreCase = true)) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.YOUTUBE_MUSIC,
                        targetType = TargetType.DYNAMIC_MIX,
                        targetId = listId,
                    )
                }
                return ResolvedExternalLink(
                    originalUrl = originalUrl,
                    canonicalUrl = canonicalUrl,
                    provider = MigrationProvider.YOUTUBE_MUSIC,
                    targetType = TargetType.PLAYLIST,
                    targetId = listId,
                )
            }
            if (segments.size >= 2 && segments[0].equals("channel", ignoreCase = true) && segments[1].startsWith("UC")) {
                return ResolvedExternalLink(
                    originalUrl = originalUrl,
                    canonicalUrl = canonicalUrl,
                    provider = MigrationProvider.YOUTUBE_MUSIC,
                    targetType = TargetType.USER_PROFILE,
                    targetId = segments[1],
                )
            }
            if (segments.isNotEmpty() && segments[0].startsWith("@") && segments[0].length > 1) {
                return ResolvedExternalLink(
                    originalUrl = originalUrl,
                    canonicalUrl = canonicalUrl,
                    provider = MigrationProvider.YOUTUBE_MUSIC,
                    targetType = TargetType.USER_PROFILE,
                    targetId = segments[0],
                )
            }
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.YOUTUBE_MUSIC,
                targetType = TargetType.INVALID,
            )
        }

        // Deezer
        if (isDeezerHost(host)) {
            val cleanSegments = stripLocalePrefix(segments)
            val playlistIdx = cleanSegments.indexOfFirst { it.equals("playlist", ignoreCase = true) }
            if (playlistIdx >= 0 && playlistIdx + 1 < cleanSegments.size) {
                val id = cleanSegments[playlistIdx + 1].takeWhile { it.isDigit() }
                if (id.isNotEmpty()) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.DEEZER,
                        targetType = TargetType.PLAYLIST,
                        targetId = id,
                    )
                }
            }
            val profileIdx = cleanSegments.indexOfFirst {
                it.equals("profile", ignoreCase = true) || it.equals("user", ignoreCase = true)
            }
            if (profileIdx >= 0 && profileIdx + 1 < cleanSegments.size) {
                val id = cleanSegments[profileIdx + 1].takeWhile { it.isDigit() }
                if (id.isNotEmpty()) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.DEEZER,
                        targetType = TargetType.USER_PROFILE,
                        targetId = id,
                    )
                }
            }
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.DEEZER,
                targetType = TargetType.INVALID,
            )
        }

        // Apple Music
        if (isAppleMusicHost(host)) {
            val profileIdx = segments.indexOfFirst { it.equals("profile", ignoreCase = true) }
            if (profileIdx >= 0) {
                val handle = segments.getOrNull(profileIdx + 1)
                return ResolvedExternalLink(
                    originalUrl = originalUrl,
                    canonicalUrl = canonicalUrl,
                    provider = MigrationProvider.APPLE_MUSIC,
                    targetType = TargetType.UNSUPPORTED_PROFILE,
                    targetId = handle,
                    providerLabel = "Apple Music",
                )
            }
            val playlistIdx = segments.indexOfFirst { it.equals("playlist", ignoreCase = true) }
            if (playlistIdx >= 0) {
                val storefront =
                    if (playlistIdx > 0 && segments[playlistIdx - 1].length in 2..3) {
                        segments[playlistIdx - 1].lowercase(Locale.ROOT)
                    } else {
                        "us"
                    }
                val id = segments.drop(playlistIdx + 1).lastOrNull { it.startsWith("pl.") }
                    ?: segments.getOrNull(playlistIdx + 2)
                    ?: segments.getOrNull(playlistIdx + 1)
                if (!id.isNullOrBlank()) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.APPLE_MUSIC,
                        targetType = TargetType.PLAYLIST,
                        targetId = id,
                        storefront = storefront,
                    )
                }
            }
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.APPLE_MUSIC,
                targetType = TargetType.INVALID,
            )
        }

        // Spotify
        if (isSpotifyHost(host)) {
            val cleanSegments = stripSpotifyEmbedOrIntlPrefix(segments)
            val playlistIdx = cleanSegments.indexOfFirst { it.equals("playlist", ignoreCase = true) }
            if (playlistIdx >= 0 && playlistIdx + 1 < cleanSegments.size) {
                val id = cleanSegments[playlistIdx + 1].takeWhile { it.isLetterOrDigit() }
                if (id.isNotEmpty()) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.SPOTIFY,
                        targetType = TargetType.PLAYLIST,
                        targetId = id,
                    )
                }
            }
            val userIdx = cleanSegments.indexOfFirst { it.equals("user", ignoreCase = true) }
            if (userIdx >= 0 && userIdx + 1 < cleanSegments.size) {
                val userId = cleanSegments[userIdx + 1].trim()
                if (userId.isNotEmpty()) {
                    return ResolvedExternalLink(
                        originalUrl = originalUrl,
                        canonicalUrl = canonicalUrl,
                        provider = MigrationProvider.SPOTIFY,
                        targetType = TargetType.USER_PROFILE,
                        targetId = userId,
                    )
                }
            }
            return ResolvedExternalLink(
                originalUrl = originalUrl,
                canonicalUrl = canonicalUrl,
                provider = MigrationProvider.SPOTIFY,
                targetType = TargetType.INVALID,
            )
        }

        return ResolvedExternalLink(
            originalUrl = originalUrl,
            canonicalUrl = canonicalUrl,
            provider = MigrationProvider.UNSUPPORTED,
            targetType = TargetType.UNSUPPORTED_PROVIDER,
            providerLabel = host.ifBlank { null },
        )
    }

    internal suspend fun resolveRedirects(url: String): String {
        redirectResolver?.let { resolver ->
            return try {
                resolver(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w(e, "Failed to resolve short link via injected resolver: %s", url)
                url
            }
        }
        val client = httpClient ?: return url
        return withContext(Dispatchers.IO) {
            try {
                val noRedirectClient = client.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                var current = url
                repeat(MAX_REDIRECT_HOPS) {
                    val request = Request.Builder()
                        .url(current)
                        .get()
                        .header("User-Agent", DESKTOP_USER_AGENT)
                        .build()
                    val nextUrl = noRedirectClient.newCall(request).execute().use { response ->
                        if (response.code in 300..399) {
                            val location = response.header("Location")?.trim()
                            if (!location.isNullOrBlank()) {
                                resolveRelativeLocation(current, location)
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    } ?: return@withContext current
                    current = nextUrl
                }
                current
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w(e, "Failed to follow redirects for %s", url)
                url
            }
        }
    }

    companion object {
        private const val MAX_REDIRECT_HOPS = 5
        internal const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val URL_REGEX = Regex("""https?://[^\s<>"'\]\)]+""", RegexOption.IGNORE_CASE)
        private val SHORT_LINK_HOSTS = setOf(
            "spotify.link",
            "spoti.fi",
            "dzr.page.link",
            "link.deezer.com",
            "youtu.be",
        )
        private val LOCALE_SEGMENT_REGEX = Regex("""^[a-z]{2}(-[a-z]{2})?$""", RegexOption.IGNORE_CASE)
        private val SPOTIFY_INTL_SEGMENT_REGEX = Regex("""^intl-[a-z]{2}(-[a-z]{2})?$""", RegexOption.IGNORE_CASE)

        fun buildSourceKey(provider: MigrationProvider, targetId: String?): String? {
            val cleaned = targetId?.trim()?.removePrefix("VL")?.takeIf { it.isNotBlank() } ?: return null
            return "${provider.name}:$cleaned"
        }

        fun extractFirstUrl(rawText: String?): String? {
            if (rawText.isNullOrBlank()) return null
            val match = URL_REGEX.find(rawText.trim()) ?: return null
            return match.value.trimEnd('.', ',', ';', ')', ']', '}')
        }

        fun isShortLink(url: String): Boolean {
            val host = parseUri(url)?.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return false
            return host in SHORT_LINK_HOSTS
        }

        private fun isYouTubeHost(host: String): Boolean =
            host == "music.youtube.com" ||
                host == "youtube.com" ||
                host == "m.youtube.com" ||
                host == "youtu.be"

        private fun isDeezerHost(host: String): Boolean =
            host == "deezer.com" || host == "link.deezer.com" || host == "dzr.page.link"

        private fun isAppleMusicHost(host: String): Boolean =
            host == "music.apple.com" || host == "beta.music.apple.com" || host == "itunes.apple.com"

        private fun isSpotifyHost(host: String): Boolean =
            host == "open.spotify.com" || host == "play.spotify.com" || host == "spotify.link" || host == "spoti.fi"

        private fun isAmazonMusicHost(host: String): Boolean =
            host == "music.amazon.com" || host.startsWith("music.amazon.")

        private fun isTidalHost(host: String): Boolean =
            host == "tidal.com" || host == "listen.tidal.com"

        private fun stripLocalePrefix(segments: List<String>): List<String> =
            if (segments.size >= 2 && LOCALE_SEGMENT_REGEX.matches(segments[0])) {
                segments.drop(1)
            } else {
                segments
            }

        private fun stripSpotifyEmbedOrIntlPrefix(segments: List<String>): List<String> {
            var list = segments
            while (list.isNotEmpty() &&
                (list[0].equals("embed", ignoreCase = true) ||
                    list[0].equals("embed-podcast", ignoreCase = true) ||
                    SPOTIFY_INTL_SEGMENT_REGEX.matches(list[0]))
            ) {
                list = list.drop(1)
            }
            return list
        }

        private fun parseUri(url: String): URI? =
            try {
                URI(url.trim())
            } catch (_: Exception) {
                null
            }

        private fun parseQueryParams(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = urlDecode(pair.substring(0, eq))
                val value = urlDecode(pair.substring(eq + 1))
                map[key] = value
            }
            return map
        }

        private fun urlDecode(value: String): String =
            try {
                URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                value
            }

        private fun resolveRelativeLocation(baseUrl: String, location: String): String =
            try {
                URI(baseUrl).resolve(location).toString()
            } catch (_: Exception) {
                location
            }
    }
}
