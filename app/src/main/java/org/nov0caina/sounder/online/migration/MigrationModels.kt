package org.nov0caina.sounder.online.migration

enum class MigrationProvider {
    YOUTUBE_MUSIC,
    DEEZER,
    APPLE_MUSIC,
    SPOTIFY,
    CSV_TEXT,
    UNSUPPORTED,
}

enum class TargetType {
    PLAYLIST,
    USER_PROFILE,
    UNSUPPORTED_PROFILE,
    UNSUPPORTED_PROVIDER,
    PRIVATE_PLAYLIST,
    DYNAMIC_MIX,
    INVALID,
}

enum class PartialExtractionReason {
    SPOTIFY_EMBED_CAP_100,
    SPOTIFY_LOGIN_OR_CHALLENGE,
    APPLE_JWT_UNAVAILABLE,
    NETWORK_TRUNCATED,
    TRACK_LIMIT_5000,
}

enum class PlaylistConflictResolution {
    CREATE_NEW,
    MERGE_NEW_ONLY,
    REPLACE_EXISTING,
}

enum class MatchConfidence {
    HIGH,
    MEDIUM,
    UNMATCHED,
}

data class ResolvedExternalLink(
    val originalUrl: String,
    val canonicalUrl: String,
    val provider: MigrationProvider,
    val targetType: TargetType,
    val targetId: String? = null,
    val storefront: String? = null,
    val providerLabel: String? = null,
)

data class ImportedPlaylistPreview(
    val sourceId: String,
    val title: String,
    val trackCount: Int? = null,
    val coverUrl: String? = null,
    val sourceUrl: String,
    val provider: MigrationProvider,
)

data class ImportedTrackCandidate(
    val position: Int,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
    val ytVideoId: String? = null,
    /**
     * - `true`: confirmed official `MUSIC_VIDEO_TYPE_ATV` audio track.
     * - `false`: confirmed non-ATV entry (`OMV` / `UGC`); must never be imported directly.
     * - `null`: unknown ATV status (must be verified or resolved strictly via ATV search).
     */
    val isAtv: Boolean? = null,
    val artworkUrl: String? = null,
)

data class ImportedPlaylistPayload(
    val title: String,
    val sourceProvider: MigrationProvider,
    val sourceUrl: String? = null,
    val coverUrl: String? = null,
    val tracks: List<ImportedTrackCandidate>,
    val partialWarning: PartialExtractionReason? = null,
    val targetPlaylistName: String? = null,
    val sourceKey: String? = null,
    val conflictResolution: PlaylistConflictResolution = PlaylistConflictResolution.CREATE_NEW,
)

interface ExternalSourceExtractor {
    suspend fun extractProfilePlaylists(link: ResolvedExternalLink): List<ImportedPlaylistPreview>
    suspend fun extractPlaylist(link: ResolvedExternalLink): ImportedPlaylistPayload
}

class UnsupportedProfileException(
    val provider: MigrationProvider,
    override val message: String,
) : IllegalArgumentException(message)

class UnsupportedProviderException(
    val providerLabel: String?,
    override val message: String,
) : IllegalArgumentException(message)

class MigrationExtractionException(
    override val message: String,
    override val cause: Throwable? = null,
) : Exception(message, cause)
