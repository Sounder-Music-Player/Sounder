package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.online.model.OnlineTrack

class AtvTrackMatcherTest {

    private fun track(
        id: String,
        title: String,
        artist: String,
        durationMs: Long = 200_000L,
        album: String? = null,
        isStudioTrack: Boolean = true,
    ) = OnlineTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        artworkUrl = null,
        isStudioTrack = isStudioTrack,
    )

    @Test
    fun match_directConfirmedAtvFastPathsWithoutSearch() = runTest {
        var searchCalls = 0
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            searchCalls++
            emptyList()
        })
        val candidate = ImportedTrackCandidate(
            position = 0,
            title = "Official Audio",
            artist = "Band",
            durationMs = 180_000L,
            ytVideoId = "atv_xyz",
            isAtv = true,
            artworkUrl = "https://lh3.googleusercontent.com/art_xyz=w544-h544-l90-rj",
        )
        val result = matcher.match(candidate)
        assertEquals(0, searchCalls)
        assertEquals(MatchConfidence.HIGH, result.confidence)
        assertEquals("atv_xyz", result.matchedTrack?.id)
        assertEquals("https://lh3.googleusercontent.com/art_xyz=w544-h544-l90-rj", result.matchedTrack?.artworkUrl)
    }

    @Test
    fun match_directAtvFallsBackToYtImgWhenArtworkUrlMissing() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = { emptyList() })
        val candidate = ImportedTrackCandidate(
            position = 0,
            title = "Official Audio",
            artist = "Band",
            durationMs = 180_000L,
            ytVideoId = "dQw4w9WgXcQ",
            isAtv = true,
            artworkUrl = null,
        )
        val result = matcher.match(candidate)
        assertEquals(MatchConfidence.HIGH, result.confidence)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", result.matchedTrack?.artworkUrl)
    }

    @Test
    fun match_neverReturnsNonAtvCandidatesAndUpgradesOmvToAtv() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            listOf(
                track("omv_bad", "Blinding Lights", "The Weeknd", 200_000L, isStudioTrack = false),
                track("atv_good", "Blinding Lights", "The Weeknd", 200_040L, album = "After Hours", isStudioTrack = true),
            )
        })
        val omvCandidate = ImportedTrackCandidate(
            position = 0,
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = "After Hours",
            durationMs = 200_040L,
            ytVideoId = "omv_video",
            isAtv = false,
        )
        val result = matcher.match(omvCandidate)
        assertEquals(MatchConfidence.HIGH, result.confidence)
        assertEquals("atv_good", result.matchedTrack?.id)
        assertEquals("UPGRADED_FROM_NON_ATV", result.reason)
    }

    @Test
    fun match_omitsTrackWhenOnlyNonAtvExists() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            listOf(track("ugc_only", "Rare Upload", "Artist", 190_000L, isStudioTrack = false))
        })
        val res = matcher.match(ImportedTrackCandidate(0, "Rare Upload", "Artist", durationMs = 190_000L))
        assertEquals(MatchConfidence.UNMATCHED, res.confidence)
        assertNull(res.matchedTrack)
    }

    @Test
    fun match_durationDeltaFiltersOutLiveOrIntroVersions() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            listOf(
                track("long_intro", "Song Title", "Artist", 260_000L), // +60s penalty
                track("exact_studio", "Song Title", "Artist", 201_000L), // +1s boost
            )
        })
        val res = matcher.match(ImportedTrackCandidate(0, "Song Title", "Artist", durationMs = 200_000L))
        assertEquals(MatchConfidence.HIGH, res.confidence)
        assertEquals("exact_studio", res.matchedTrack?.id)
    }

    @Test
    fun match_isrcFallbackFindsAtvTrackWhenPrimaryTitleMisses() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = { query ->
            if (query == "USUG11904206") {
                listOf(track("atv_isrc", "Blinding Lights", "The Weeknd", 200_040L))
            } else {
                emptyList()
            }
        })
        val res = matcher.match(
            ImportedTrackCandidate(0, "Blinding Lights", "The Weeknd", durationMs = 200_040L, isrc = "USUG11904206")
        )
        assertEquals(MatchConfidence.HIGH, res.confidence)
        assertEquals("atv_isrc", res.matchedTrack?.id)
    }

    @Test
    fun match_sessionCacheDeduplicatesAcrossPlaylists() = runTest {
        var searchCalls = 0
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            searchCalls++
            listOf(track("atv_1", "Shared Song", "Artist", 190_000L))
        })
        val c1 = ImportedTrackCandidate(0, "Shared Song", "Artist", durationMs = 190_000L)
        val c2 = ImportedTrackCandidate(5, "Shared Song (Remastered)", "Artist", durationMs = 190_000L)
        val r1 = matcher.match(c1)
        val r2 = matcher.match(c2)
        assertEquals(1, searchCalls)
        assertEquals(r1.matchedTrack?.id, r2.matchedTrack?.id)
        assertTrue(matcher.cacheSize() == 1)
    }

    @Test
    fun parseVerifiedAtvTrack_acceptsOnlyExplicitAtvAndRejectsOmvUgc() {
        val atvJson = """
            {
              "contents": {
                "singleColumnMusicWatchNextResultsRenderer": {
                  "tabbedRenderer": {
                    "watchNextTabbedResultsRenderer": {
                      "tabs": [ {
                        "tabRenderer": {
                          "content": {
                            "musicQueueRenderer": {
                              "content": {
                                "playlistPanelRenderer": {
                                  "contents": [ {
                                    "playlistPanelVideoRenderer": {
                                      "videoId": "atv_ok_1234",
                                      "title": { "runs": [ { "text": "Studio Song" } ] },
                                      "shortBylineText": { "runs": [ { "text": "Studio Artist" } ] },
                                      "lengthText": { "runs": [ { "text": "3:20" } ] },
                                      "navigationEndpoint": {
                                        "watchEndpoint": {
                                          "videoId": "atv_ok_1234",
                                          "watchEndpointMusicSupportedConfigs": {
                                            "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_ATV" }
                                          }
                                        }
                                      }
                                    }
                                  } ]
                                }
                              }
                            }
                          }
                        }
                      } ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val omvJson = atvJson.replace("MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OMV")
        val ugcJson = atvJson.replace("MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_UGC")

        val verified = org.nov0caina.sounder.online.innertube.InnerTubeParser.parseVerifiedAtvTrack(atvJson, "atv_ok_1234")
        assertEquals("atv_ok_1234", verified?.id)
        assertTrue(verified?.isStudioTrack == true)
        assertNull(org.nov0caina.sounder.online.innertube.InnerTubeParser.parseVerifiedAtvTrack(omvJson, "atv_ok_1234"))
        assertNull(org.nov0caina.sounder.online.innertube.InnerTubeParser.parseVerifiedAtvTrack(ugcJson, "atv_ok_1234"))
    }

    @Test
    fun match_splitsEmbeddedArtistDashTitleForReuploaderUploadsStrictlyAtv() = runTest {
        val matcher = AtvTrackMatcher(searchAtvSongs = { query ->
            if (query.contains("Bottled Wind") && query.contains("Polar Bear Club")) {
                listOf(
                    track("ugc_bad", "Polar Bear Club - Bottled Wind", "TheMusicDelivery", 190_000L, isStudioTrack = false),
                    track("atv_good", "Bottled Wind", "Polar Bear Club", 190_000L, isStudioTrack = true),
                )
            } else {
                emptyList()
            }
        })
        val candidate = ImportedTrackCandidate(
            position = 0,
            title = "Polar Bear Club - Bottled Wind",
            artist = "TheMusicDelivery",
            durationMs = 190_000L,
            ytVideoId = "ugc_orig",
            isAtv = false,
        )
        val result = matcher.match(candidate)
        assertEquals(MatchConfidence.HIGH, result.confidence)
        assertEquals("atv_good", result.matchedTrack?.id)
        assertEquals("UPGRADED_FROM_NON_ATV", result.reason)
    }
}
