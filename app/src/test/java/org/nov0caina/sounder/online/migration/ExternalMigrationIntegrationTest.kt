package org.nov0caina.sounder.online.migration

import android.net.TestUri
import android.net.Uri
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.music.MusicRepositoryImpl
import org.nov0caina.sounder.online.db.OnlinePlaylistTrackEntity
import org.nov0caina.sounder.online.download.PlaylistDownloadResolver
import org.nov0caina.sounder.online.download.PlaylistDownloadStatus
import org.nov0caina.sounder.online.innertube.InnerTubeClient
import org.nov0caina.sounder.online.migration.ui.ExternalMigrationBridge
import org.nov0caina.sounder.online.model.OnlineSong
import org.nov0caina.sounder.online.model.OnlineTrack

class ExternalMigrationIntegrationTest {

    private fun fakeUri(raw: String): Uri = TestUri.parse(raw)

    private fun newReportStore(): MigrationReportStore {
        val dir = Files.createTempDirectory("sounder_mig_integration").toFile()
        dir.deleteOnExit()
        return MigrationReportStore(dir.resolve("payloads"), dir.resolve("reports"))
    }

    @Test
    fun shareIntentToRouter_extractsAndResolvesShortlink() = runTest {
        ExternalMigrationBridge.postSharedText("Listen to this! https://spotify.link/demo123")
        val received = ExternalMigrationBridge.consumeSharedText()
        assertEquals("Listen to this! https://spotify.link/demo123", received)
        assertNull(ExternalMigrationBridge.consumeSharedText())

        val router = ExternalLinkRouter(
            httpClient = null,
            redirectResolver = { "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M" },
        )
        val resolved = router.resolve(received!!)
        assertEquals(MigrationProvider.SPOTIFY, resolved.provider)
        assertEquals(TargetType.PLAYLIST, resolved.targetType)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", resolved.targetId)
    }

    @Test
    fun endToEnd_youtubeLargePlaylist_preservesOrder_upgradesOmv_omitsUnmatched_andLeavesDownloadAvailable() = runTest {
        // 102 tracks: 100 ATV on page 1 + 1 OMV (upgraded) + 1 UGC (no ATV counterpart -> dropped) on page 2
        val page1Items = (1..100).joinToString(",") { i ->
            """
            {
              "musicResponsiveListItemRenderer": {
                "playlistItemData": { "videoId": "atv_$i" },
                "navigationEndpoint": { "watchEndpoint": { "videoId": "atv_$i", "watchEndpointMusicSupportedConfigs": { "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_ATV" } } } },
                "flexColumns": [
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song $i" } ] } } },
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist $i" }, { "text": " • " }, { "text": "3:00" } ] } } }
                ]
              }
            }
            """.trimIndent()
        }
        val page1 = """
            {
              "header": { "musicDetailHeaderRenderer": { "title": { "runs": [ { "text": "Mega Mix" } ] } } },
              "contents": { "singleColumnBrowseResultsRenderer": { "tabs": [ { "tabRenderer": { "content": { "sectionListRenderer": { "contents": [ {
                "musicPlaylistShelfRenderer": {
                  "contents": [
                    $page1Items,
                    { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": { "token": "CONT_2" } } } }
                  ]
                }
              } ] } } } } ] } }
            }
        """.trimIndent()
        val page2 = """
            {
              "onResponseReceivedActions": [ { "appendContinuationItemsAction": { "continuationItems": [
                {
                  "musicResponsiveListItemRenderer": {
                    "playlistItemData": { "videoId": "omv_101" },
                    "navigationEndpoint": { "watchEndpoint": { "videoId": "omv_101", "watchEndpointMusicSupportedConfigs": { "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_OMV" } } } },
                    "flexColumns": [
                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Hit Video" } ] } } },
                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Pop Star" }, { "text": " • " }, { "text": "3:20" } ] } } }
                    ]
                  }
                },
                {
                  "musicResponsiveListItemRenderer": {
                    "playlistItemData": { "videoId": "ugc_102" },
                    "navigationEndpoint": { "watchEndpoint": { "videoId": "ugc_102", "watchEndpointMusicSupportedConfigs": { "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_UGC" } } } },
                    "flexColumns": [
                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Obscure Cover" } ] } } },
                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Bedroom Fan" }, { "text": " • " }, { "text": "2:50" } ] } } }
                    ]
                  }
                }
              ] } } ]
            }
        """.trimIndent()

        val fakeClient = object : InnerTubeClient() {
            override suspend fun fetchBrowseWithContinuation(
                browseId: String?,
                continuation: String?,
                params: String?,
                hl: String,
            ): String? = if (continuation == "CONT_2") page2 else page1

            override suspend fun searchSongsLightweight(query: String): List<OnlineTrack> =
                searchSongsLightweightStrict(query)

            override suspend fun searchSongsLightweightStrict(query: String): List<OnlineTrack> =
                if (query.contains("Hit Video")) {
                    listOf(
                        OnlineTrack("omv_101", "Hit Video", "Pop Star", null, 200_000L, null, isStudioTrack = false),
                        OnlineTrack("atv_upgraded_101", "Hit Video", "Pop Star", "Pop Album", 200_000L, null, isStudioTrack = true),
                    )
                } else {
                    emptyList()
                }
        }

        val extractor = YouTubeMusicSourceExtractor(fakeClient)
        val router = ExternalLinkRouter(httpClient = null)
        val payload = extractor.extractPlaylist(router.classify("https://music.youtube.com/playlist?list=PL_MEGA"))
        assertEquals(102, payload.tracks.size)

        val persistedRows = mutableListOf<OnlinePlaylistTrackEntity>()
        val runner = PlaylistMigrationRunner(
            matcher = AtvTrackMatcher(fakeClient),
            reportStore = newReportStore(),
            commitPlaylist = { name, _, tracks, _, _, _ ->
                tracks.forEachIndexed { idx, t ->
                    persistedRows.add(
                        OnlinePlaylistTrackEntity(
                            playlistName = name,
                            songUid = "uid_${t.id}",
                            trackId = t.id,
                            title = t.title,
                            artist = t.artist,
                            album = t.album,
                            durationMs = t.durationMs,
                            artworkUrl = t.artworkUrl,
                            position = idx,
                        )
                    )
                }
                name
            },
            maxConcurrency = 2,
            pacingDelayMs = 0L,
            delayFn = {},
        )

        val report = runner.run("yt_mega", listOf(payload))
        assertEquals(MigrationJobStatus.PARTIAL, report.status)
        assertEquals(101, report.importedCount)
        assertEquals(1, report.unmatchedCount)
        assertTrue(persistedRows.none { it.trackId == "omv_101" || it.trackId == "ugc_102" })
        assertEquals("atv_upgraded_101", persistedRows.last().trackId)

        // Simulate reload ordering using reversed rows
        val reloadedMap = MusicRepositoryImpl.buildOnlineTracksMap(
            onlineTracks = persistedRows.reversed(),
            uriParser = ::fakeUri,
        )
        val reloadedSongs = reloadedMap["mega mix"].orEmpty()
        assertEquals(101, reloadedSongs.size)
        assertEquals("atv_1", reloadedSongs.first().onlineTrack.id)
        assertEquals("atv_upgraded_101", reloadedSongs.last().onlineTrack.id)

        // Zero automatic downloads: PlaylistDownloadResolver reports AVAILABLE with all 101 pending.
        val summary = PlaylistDownloadResolver.resolve(
            songs = reloadedSongs,
            isDownloaded = { false },
            isEnqueuedOrDownloading = { false },
            findLocalLibrarySong = { null },
            findTrackedDownloadForLocalSong = { null },
            uriBuilder = ::fakeUri,
        )
        assertEquals(PlaylistDownloadStatus.AVAILABLE, summary.status)
        assertEquals(101, summary.totalOnlineCount)
        assertEquals(0, summary.downloadedCount)
        assertEquals(101, summary.pendingTracks.size)
    }

    @Test
    fun endToEnd_deezerProfileAndSpotifyCapAndAppleProfileAndCsvFallback() = runTest {
        // Apple Music profile rejected cleanly
        val router = ExternalLinkRouter(httpClient = null)
        assertEquals(
            TargetType.UNSUPPORTED_PROFILE,
            router.classify("https://music.apple.com/profile/alice").targetType,
        )

        // Spotify short embed uses zero WebView; 100-track embed warns cleanly
        var webViewInvoked = false
        val shortHtml = """
            <script id="__NEXT_DATA__" type="application/json">
              {"props":{"pageProps":{"state":{"data":{"entity":{"name":"Quick","trackList":[{"title":"A","subtitle":"B","duration":180000}]}}}}}}
            </script>
        """.trimIndent()
        val spExtractor = SpotifySourceExtractor(
            httpClient = null,
            webViewPlaylistFallback = {
                webViewInvoked = true
                SpotifyWebViewFallback.WebViewPlaylistResult(null, null, emptyList(), true)
            },
            httpGet = { shortHtml },
        )
        val spShort = spExtractor.extractPlaylist(router.classify("https://open.spotify.com/playlist/short1"))
        assertFalse(webViewInvoked)
        assertEquals(1, spShort.tracks.size)

        // Deezer profile + overlapping playlists share matcher session cache
        val dzExtractor = DeezerSourceExtractor(
            httpClient = null,
            getJson = { url ->
                when {
                    url.contains("/user/7/playlists") ->
                        """{"data":[{"id":1,"title":"Mix 1","nb_tracks":1,"public":true},{"id":2,"title":"Mix 2","nb_tracks":1,"public":true}]}"""
                    url.endsWith("/playlist/1") ->
                        """{"title":"Mix 1","nb_tracks":1,"tracks":{"data":[{"title":"Same","duration":200,"isrc":"ISRC1","artist":{"name":"Solo"}}]}}"""
                    url.endsWith("/playlist/2") ->
                        """{"title":"Mix 2","nb_tracks":1,"tracks":{"data":[{"title":"Same","duration":200,"isrc":"ISRC1","artist":{"name":"Solo"}}]}}"""
                    else -> null
                }
            },
        )
        val previews = dzExtractor.extractProfilePlaylists(router.classify("https://www.deezer.com/profile/7"))
        assertEquals(2, previews.size)
        val p1 = dzExtractor.extractPlaylist(router.classify(previews[0].sourceUrl))
        val p2 = dzExtractor.extractPlaylist(router.classify(previews[1].sourceUrl))

        var searches = 0
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            searches++
            listOf(OnlineTrack("atv_same", "Same", "Solo", null, 200_000L, null, isStudioTrack = true))
        })
        val csvPayload = CsvAndTextSourceExtractor().parse("Solo - Same", "Text Mix")

        val report = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = newReportStore(),
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxConcurrency = 1,
            pacingDelayMs = 0L,
            delayFn = {},
        ).run("multi", listOf(p1, p2, csvPayload))

        assertEquals(MigrationJobStatus.COMPLETED, report.status)
        assertEquals(3, report.importedCount)
        assertEquals(1, searches) // Deduplicated across all 3 payloads!
    }
}
