package org.nov0caina.sounder.online.migration

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.nov0caina.sounder.online.innertube.InnerTubeClient
import org.nov0caina.sounder.online.innertube.InnerTubeParser

/**
 * YouTube Music / YouTube source extractor built on Sounder's native [InnerTubeClient].
 *
 * - Supports continuation pagination beyond 100 tracks for public/unlisted `VL...` playlists.
 * - Supports channel (`UC...`) and `@handle` public playlist discovery.
 * - Strictly tags each entry with `isAtv` (`MUSIC_VIDEO_TYPE_ATV` only); non-ATV (`OMV`/`UGC`)
 *   items are never marked for direct import and must pass through ATV-only upgrade search.
 */
@Singleton
class YouTubeMusicSourceExtractor @Inject constructor(
    private val innerTubeClient: InnerTubeClient,
) : ExternalSourceExtractor {

    override suspend fun extractProfilePlaylists(link: ResolvedExternalLink): List<ImportedPlaylistPreview> =
        withContext(Dispatchers.IO) {
            val rawId = link.targetId?.takeIf { it.isNotBlank() }
                ?: throw MigrationExtractionException("Missing YouTube channel ID or handle")

            val channelBrowseId =
                if (rawId.startsWith("@")) {
                    innerTubeClient.resolveNavigationBrowseId("https://music.youtube.com/$rawId")
                        ?: innerTubeClient.resolveNavigationBrowseId("https://www.youtube.com/$rawId")
                        ?: throw MigrationExtractionException("Could not resolve YouTube handle $rawId")
                } else {
                    rawId
                }

            val initialJson = innerTubeClient.fetchBrowseWithContinuation(browseId = channelBrowseId)
                ?: throw MigrationExtractionException("Could not load YouTube channel playlists")
            val initialParsed = InnerTubeParser.parseChannelPublicPlaylists(initialJson)

            val allPlaylists = LinkedHashMap<String, ImportedPlaylistPreview>()
            fun addAll(items: List<InnerTubeParser.MigrationChannelPlaylist>) {
                for (item in items) {
                    val listId = item.browseId.removePrefix("VL")
                    if (!allPlaylists.containsKey(listId)) {
                        allPlaylists[listId] = ImportedPlaylistPreview(
                            sourceId = item.browseId,
                            title = item.title,
                            trackCount = item.trackCount,
                            coverUrl = item.coverUrl,
                            sourceUrl = "https://music.youtube.com/playlist?list=$listId",
                            provider = MigrationProvider.YOUTUBE_MUSIC,
                        )
                    }
                }
            }

            addAll(initialParsed.playlists)

            // If the channel exposes a dedicated Playlists tab, browse it for the full list.
            val tabBrowseId = initialParsed.playlistsTabBrowseId
            var nextContinuation = initialParsed.continuationToken
            if (!tabBrowseId.isNullOrBlank()) {
                val tabJson = innerTubeClient.fetchBrowseWithContinuation(
                    browseId = tabBrowseId,
                    params = initialParsed.playlistsTabParams,
                )
                if (!tabJson.isNullOrBlank()) {
                    val tabParsed = InnerTubeParser.parseChannelPublicPlaylists(tabJson)
                    addAll(tabParsed.playlists)
                    nextContinuation = tabParsed.continuationToken
                }
            }

            val seenTokens = HashSet<String>()
            var pages = 0
            while (!nextContinuation.isNullOrBlank() && pages < MAX_PAGES && seenTokens.add(nextContinuation)) {
                pages++
                val contJson = innerTubeClient.fetchBrowseWithContinuation(continuation = nextContinuation) ?: break
                val contParsed = InnerTubeParser.parseChannelPublicPlaylists(contJson)
                addAll(contParsed.playlists)
                nextContinuation = contParsed.continuationToken
            }

            allPlaylists.values.toList()
        }

    override suspend fun extractPlaylist(link: ResolvedExternalLink): ImportedPlaylistPayload =
        withContext(Dispatchers.IO) {
            val rawListId = link.targetId?.takeIf { it.isNotBlank() }
                ?: throw MigrationExtractionException("Missing YouTube playlist ID")
            val browseId = if (rawListId.startsWith("VL")) rawListId else "VL$rawListId"

            val firstJson = innerTubeClient.fetchBrowseWithContinuation(browseId = browseId)
                ?: throw MigrationExtractionException("Could not load YouTube playlist")
            val firstPage = InnerTubeParser.parseMigrationPlaylistPage(firstJson)

            val candidates = mutableListOf<ImportedTrackCandidate>()
            var hitTrackLimit = false
            fun appendPage(page: InnerTubeParser.MigrationPlaylistPage) {
                for (item in page.items) {
                    if (candidates.size >= MAX_TRACKS) {
                        hitTrackLimit = true
                        break
                    }
                    candidates.add(
                        ImportedTrackCandidate(
                            position = candidates.size,
                            title = item.title,
                            artist = item.artist,
                            album = item.album,
                            durationMs = item.durationMs,
                            ytVideoId = item.videoId,
                            isAtv = item.isAtv,
                            artworkUrl = item.artworkUrl,
                        )
                    )
                }
            }

            appendPage(firstPage)

            val seenTokens = HashSet<String>()
            var continuation = firstPage.continuationToken
            var pages = 0
            while (!continuation.isNullOrBlank() && pages < MAX_PAGES && candidates.size < MAX_TRACKS && seenTokens.add(continuation)) {
                pages++
                val contJson = innerTubeClient.fetchBrowseWithContinuation(continuation = continuation) ?: break
                val contPage = InnerTubeParser.parseMigrationPlaylistPage(contJson)
                if (contPage.items.isEmpty()) break
                appendPage(contPage)
                continuation = contPage.continuationToken
            }
            if (candidates.size >= MAX_TRACKS && !continuation.isNullOrBlank()) {
                hitTrackLimit = true
            }

            val canonicalSourceUrl = "https://music.youtube.com/playlist?list=${rawListId.removePrefix("VL")}"
            ImportedPlaylistPayload(
                title = firstPage.title ?: "YouTube Music Playlist",
                sourceProvider = MigrationProvider.YOUTUBE_MUSIC,
                sourceUrl = canonicalSourceUrl,
                coverUrl = PlaylistCoverPolicy.resolvePersistableCoverUrl(
                    provider = MigrationProvider.YOUTUBE_MUSIC,
                    sourceUrl = canonicalSourceUrl,
                    coverUrl = firstPage.coverUrl,
                ),
                tracks = candidates,
                partialWarning = if (hitTrackLimit) PartialExtractionReason.TRACK_LIMIT_5000 else null,
                sourceKey = ExternalLinkRouter.buildSourceKey(MigrationProvider.YOUTUBE_MUSIC, rawListId),
            )
        }

    companion object {
        private const val MAX_PAGES = 50
        private const val MAX_TRACKS = 5_000
    }
}
