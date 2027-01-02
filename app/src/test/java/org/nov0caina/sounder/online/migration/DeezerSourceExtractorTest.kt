package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeezerSourceExtractorTest {

    @Test
    fun extractPlaylist_aggregatesMultiPageTracksWithDurationAndIsrc() = runTest {
        val metaJson = """
            {
              "title": "Chill Vibes",
              "picture_xl": "https://cdn/cover_xl.jpg",
              "nb_tracks": 2,
              "tracks": {
                "data": [
                  {
                    "title": "Track One",
                    "duration": 200,
                    "isrc": "USRC10000001",
                    "artist": { "name": "Artist A" },
                    "album": { "title": "Album A" }
                  }
                ],
                "next": "https://api.deezer.com/playlist/99/tracks?index=1&limit=100"
              }
            }
        """.trimIndent()
        val page2Json = """
            {
              "data": [
                {
                  "title": "Track Two",
                  "duration": 185,
                  "isrc": "USRC10000002",
                  "artist": { "name": "Artist B" },
                  "album": { "title": "Album B" }
                }
              ]
            }
        """.trimIndent()

        val extractor = DeezerSourceExtractor(
            httpClient = null,
            getJson = { url ->
                when (url) {
                    "https://api.deezer.com/playlist/99" -> metaJson
                    "https://api.deezer.com/playlist/99/tracks?index=1&limit=100" -> page2Json
                    else -> null
                }
            },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://www.deezer.com/playlist/99",
            canonicalUrl = "https://www.deezer.com/playlist/99",
            provider = MigrationProvider.DEEZER,
            targetType = TargetType.PLAYLIST,
            targetId = "99",
        )

        val payload = extractor.extractPlaylist(link)
        assertEquals("Chill Vibes", payload.title)
        assertEquals("https://cdn/cover_xl.jpg", payload.coverUrl)
        assertEquals(2, payload.tracks.size)
        assertNull(payload.partialWarning)
        assertEquals("USRC10000001", payload.tracks[0].isrc)
        assertEquals(200_000L, payload.tracks[0].durationMs)
        assertEquals("USRC10000002", payload.tracks[1].isrc)
        assertEquals(1, payload.tracks[1].position)
    }

    @Test
    fun extractProfilePlaylists_filtersPrivatePlaylists() = runTest {
        val pageJson = """
            {
              "data": [
                { "id": 10, "title": "Public Mix", "nb_tracks": 25, "public": true, "link": "https://www.deezer.com/playlist/10" },
                { "id": 11, "title": "Secret Mix", "nb_tracks": 5, "public": false, "link": "https://www.deezer.com/playlist/11" }
              ]
            }
        """.trimIndent()
        val extractor = DeezerSourceExtractor(
            httpClient = null,
            getJson = { pageJson },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://www.deezer.com/profile/42",
            canonicalUrl = "https://www.deezer.com/profile/42",
            provider = MigrationProvider.DEEZER,
            targetType = TargetType.USER_PROFILE,
            targetId = "42",
        )
        val previews = extractor.extractProfilePlaylists(link)
        assertEquals(1, previews.size)
        assertEquals("Public Mix", previews[0].title)
        assertEquals(25, previews[0].trackCount)
    }
}
