package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.online.innertube.InnerTubeClient

class YouTubeMusicSourceExtractorTest {

    private class FakeInnerTubeClient(
        private val browseResponses: Map<String, String>,
        private val continuationResponses: Map<String, String> = emptyMap(),
        private val resolvedUrls: Map<String, String> = emptyMap(),
    ) : InnerTubeClient() {
        override suspend fun fetchBrowseWithContinuation(
            browseId: String?,
            continuation: String?,
            params: String?,
            hl: String,
        ): String? {
            if (!continuation.isNullOrBlank()) return continuationResponses[continuation]
            return browseResponses[browseId]
        }

        override suspend fun resolveNavigationBrowseId(url: String): String? = resolvedUrls[url]
    }

    private fun trackRendererJson(
        videoId: String,
        title: String,
        artist: String,
        musicVideoType: String,
        duration: String = "3:30",
    ): String = """
        {
          "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "$videoId" },
            "navigationEndpoint": {
              "watchEndpoint": {
                "videoId": "$videoId",
                "watchEndpointMusicSupportedConfigs": {
                  "watchEndpointMusicConfig": { "musicVideoType": "$musicVideoType" }
                }
              }
            },
            "thumbnail": {
              "musicThumbnailRenderer": {
                "thumbnail": { "thumbnails": [ { "url": "https://lh3.googleusercontent.com/track_$videoId=w120-h120" } ] }
              }
            },
            "flexColumns": [
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "$title" } ] } } },
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "$artist" }, { "text": " • " }, { "text": "$duration" } ] } } }
            ]
          }
        }
    """.trimIndent()

    @Test
    fun extractPlaylist_followsContinuationsAndClassifiesAtvVsNonAtvStrictly() = runTest {
        val page1 = """
            {
              "header": {
                "musicDetailHeaderRenderer": {
                  "title": { "runs": [ { "text": "Road Trip" } ] },
                  "thumbnail": {
                    "croppedSquareThumbnailRenderer": {
                      "thumbnail": { "thumbnails": [ { "url": "https://lh3.googleusercontent.com/abc=w120-h120" } ] }
                    }
                  }
                }
              },
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [ {
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [ {
                            "musicPlaylistShelfRenderer": {
                              "contents": [
                                ${trackRendererJson("atv_1", "Song One", "Artist One", "MUSIC_VIDEO_TYPE_ATV")},
                                ${trackRendererJson("omv_1", "Song Two Video", "Artist Two", "MUSIC_VIDEO_TYPE_OMV")},
                                { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": { "token": "TOK_2" } } } }
                              ]
                            }
                          } ]
                        }
                      }
                    }
                  } ]
                }
              }
            }
        """.trimIndent()

        val page2 = """
            {
              "onResponseReceivedActions": [ {
                "appendContinuationItemsAction": {
                  "continuationItems": [
                    ${trackRendererJson("ugc_1", "Fan Upload", "Artist Three", "MUSIC_VIDEO_TYPE_UGC")},
                    ${trackRendererJson("atv_2", "Song Four", "Artist Four", "MUSIC_VIDEO_TYPE_ATV", "4:05")}
                  ]
                }
              } ]
            }
        """.trimIndent()

        val extractor = YouTubeMusicSourceExtractor(
            FakeInnerTubeClient(
                browseResponses = mapOf("VLPL_BIG" to page1),
                continuationResponses = mapOf("TOK_2" to page2),
            )
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://music.youtube.com/playlist?list=PL_BIG",
            canonicalUrl = "https://music.youtube.com/playlist?list=PL_BIG",
            provider = MigrationProvider.YOUTUBE_MUSIC,
            targetType = TargetType.PLAYLIST,
            targetId = "PL_BIG",
        )

        val payload = extractor.extractPlaylist(link)
        assertEquals("Road Trip", payload.title)
        // Option 2A: non-editorial PL... playlist cover is rejected so Sounder draws native 2x2 ATV art.
        assertEquals(null, payload.coverUrl)
        assertEquals(4, payload.tracks.size)
        assertEquals(listOf(0, 1, 2, 3), payload.tracks.map { it.position })
        assertTrue(payload.tracks[0].isAtv == true)
        assertFalse(payload.tracks[1].isAtv == true)
        assertFalse(payload.tracks[2].isAtv == true)
        assertTrue(payload.tracks[3].isAtv == true)
        assertEquals(245_000L, payload.tracks[3].durationMs)
        assertTrue(payload.tracks[0].artworkUrl!!.contains("track_atv_1=w544-h544-l90-rj"))
        assertTrue(payload.tracks[3].artworkUrl!!.contains("track_atv_2=w544-h544-l90-rj"))

        // Verified official editorial RDCLAK... playlist preserves its square lh3 cover.
        val editorialExtractor = YouTubeMusicSourceExtractor(
            FakeInnerTubeClient(
                browseResponses = mapOf("VLRDCLAK5uy_ED" to page1),
                continuationResponses = mapOf("TOK_2" to page2),
            )
        )
        val editorialPayload = editorialExtractor.extractPlaylist(
            link.copy(
                originalUrl = "https://music.youtube.com/playlist?list=RDCLAK5uy_ED",
                canonicalUrl = "https://music.youtube.com/playlist?list=RDCLAK5uy_ED",
                targetId = "RDCLAK5uy_ED",
            )
        )
        assertTrue(editorialPayload.coverUrl!!.contains("=w544-h544"))
    }

    @Test
    fun extractProfilePlaylists_resolvesHandleAndListsPublicPlaylists() = runTest {
        val channelJson = """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [ {
                    "tabRenderer": {
                      "title": "Playlists",
                      "content": {
                        "sectionListRenderer": {
                          "contents": [ {
                            "gridRenderer": {
                              "items": [
                                {
                                  "musicTwoRowItemRenderer": {
                                    "title": { "runs": [ { "text": "Gym Hits" } ] },
                                    "subtitle": { "runs": [ { "text": "Playlist • 42 songs" } ] },
                                    "navigationEndpoint": { "browseEndpoint": { "browseId": "VLPL_GYM" } }
                                  }
                                }
                              ]
                            }
                          } ]
                        }
                      }
                    }
                  } ]
                }
              }
            }
        """.trimIndent()

        val extractor = YouTubeMusicSourceExtractor(
            FakeInnerTubeClient(
                browseResponses = mapOf("UC_CHANNEL_1" to channelJson),
                resolvedUrls = mapOf("https://music.youtube.com/@demo" to "UC_CHANNEL_1"),
            )
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://music.youtube.com/@demo",
            canonicalUrl = "https://music.youtube.com/@demo",
            provider = MigrationProvider.YOUTUBE_MUSIC,
            targetType = TargetType.USER_PROFILE,
            targetId = "@demo",
        )

        val previews = extractor.extractProfilePlaylists(link)
        assertEquals(1, previews.size)
        assertEquals("Gym Hits", previews[0].title)
        assertEquals(42, previews[0].trackCount)
        assertEquals("https://music.youtube.com/playlist?list=PL_GYM", previews[0].sourceUrl)
    }
}
