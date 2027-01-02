package org.nov0caina.sounder.online.migration

import java.net.URI
import java.util.Locale

/**
 * Enforces Sounder's square HD playlist cover policy (Option 2A):
 * - Spotify, Deezer, and Apple Music keep their official square HD playlist cover.
 * - YouTube Music / YouTube ONLY persist covers for official verified editorial `RDCLAK...`
 *   playlists hosted on `lh3.googleusercontent.com` or `yt3.googleusercontent.com`.
 * - Video-frame thumbnails (`i.ytimg.com` / `ytimg.com/vi/`) and auto-generated cropped video
 *   collages from user or channel playlists (`PL...`, etc.) are rejected so Sounder renders its
 *   native crisp 2x2 square album-art mosaic from the imported official audio tracks.
 */
object PlaylistCoverPolicy {
    fun resolvePersistableCoverUrl(
        provider: MigrationProvider,
        sourceUrl: String?,
        coverUrl: String?,
    ): String? {
        val candidate = coverUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val lower = candidate.lowercase(Locale.ROOT)

        // Never persist video-frame thumbnails from any provider.
        if (lower.contains("i.ytimg.com") || lower.contains("ytimg.com/vi/") || lower.contains("yt3.ggpht.com")) {
            return null
        }

        return when (provider) {
            MigrationProvider.YOUTUBE_MUSIC -> {
                val listId = extractYouTubeListId(sourceUrl)
                val isOfficialEditorial = listId != null && listId.startsWith("RDCLAK", ignoreCase = true)
                val isGoogleArtHost =
                    lower.contains("lh3.googleusercontent.com") || lower.contains("yt3.googleusercontent.com")
                if (isOfficialEditorial && isGoogleArtHost) {
                    candidate
                } else {
                    null
                }
            }
            MigrationProvider.DEEZER,
            MigrationProvider.SPOTIFY,
            MigrationProvider.APPLE_MUSIC,
            -> candidate
            MigrationProvider.CSV_TEXT,
            MigrationProvider.UNSUPPORTED,
            -> null
        }
    }

    internal fun extractYouTubeListId(sourceUrl: String?): String? {
        val raw = sourceUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val query = URI(raw).rawQuery ?: return null
            query.split('&')
                .asSequence()
                .map { it.split('=', limit = 2) }
                .firstOrNull { it.size == 2 && it[0].equals("list", ignoreCase = true) }
                ?.get(1)
                ?.removePrefix("VL")
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}
