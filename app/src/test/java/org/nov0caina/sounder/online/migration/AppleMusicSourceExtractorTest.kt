package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppleMusicSourceExtractorTest {

    private val fakeJwt = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJBTVAifQ.sig123456"

    private val sampleHtml = """
        <html>
          <head><script src="/assets/index-abc123.js"></script></head>
          <body>
            <script type="application/json" id="serialized-server-data">
              [{"data":{"seoData":{"pageTitle":"Today Hits - Apple Music"},"sections":[{"items":[
                {"itemKind":"trackLockup","title":"SSR Track","artistName":"SSR Artist","tertiaryTitle":"SSR Album","duration":180000}
              ]}]}}]
            </script>
          </body>
        </html>
    """.trimIndent()

    @Test
    fun extractPlaylist_usesJwtAndPaginatesAmpApi() = runTest {
        val page1 = """
            {
              "data": [{
                "attributes": {
                  "name": "Today Hits",
                  "artwork": { "url": "https://img/{w}x{h}bb.{f}" }
                },
                "relationships": {
                  "tracks": {
                    "data": [
                      { "attributes": { "name": "Song 1", "artistName": "Artist 1", "albumName": "Album 1", "durationInMillis": 210000, "isrc": "US111" } }
                    ],
                    "next": "/v1/catalog/us/playlists/pl.123/tracks?offset=1"
                  }
                }
              }]
            }
        """.trimIndent()
        val page2 = """
            {
              "data": [
                { "attributes": { "name": "Song 2", "artistName": "Artist 2", "albumName": "Album 2", "durationInMillis": 195000, "isrc": "US222" } }
              ]
            }
        """.trimIndent()

        val extractor = AppleMusicSourceExtractor(
            httpClient = null,
            tokenCache = AppleMusicSourceExtractor.InMemoryTokenCache(),
            httpGet = { url, headers ->
                when {
                    url.contains("music.apple.com/us/playlist/") -> AppleMusicSourceExtractor.HttpTextResponse(200, sampleHtml)
                    url.endsWith("/assets/index-abc123.js") -> AppleMusicSourceExtractor.HttpTextResponse(200, "var t=\"$fakeJwt\";")
                    url.contains("include=tracks") && headers["Authorization"] == "Bearer $fakeJwt" ->
                        AppleMusicSourceExtractor.HttpTextResponse(200, page1)
                    url.contains("offset=1") -> AppleMusicSourceExtractor.HttpTextResponse(200, page2)
                    else -> AppleMusicSourceExtractor.HttpTextResponse(404, null)
                }
            },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://music.apple.com/us/playlist/today-hits/pl.123",
            canonicalUrl = "https://music.apple.com/us/playlist/today-hits/pl.123",
            provider = MigrationProvider.APPLE_MUSIC,
            targetType = TargetType.PLAYLIST,
            targetId = "pl.123",
            storefront = "us",
        )

        val payload = extractor.extractPlaylist(link)
        assertEquals("Today Hits", payload.title)
        assertEquals("https://img/600x600bb.jpg", payload.coverUrl)
        assertEquals(2, payload.tracks.size)
        assertEquals("US111", payload.tracks[0].isrc)
        assertEquals("US222", payload.tracks[1].isrc)
        assertNull(payload.partialWarning)
    }

    @Test
    fun extractPlaylist_fallsBackToSsrWithWarningWhenJwtUnavailable() = runTest {
        val extractor = AppleMusicSourceExtractor(
            httpClient = null,
            tokenCache = AppleMusicSourceExtractor.InMemoryTokenCache(),
            httpGet = { url, _ ->
                if (url.contains("music.apple.com/us/playlist/")) {
                    AppleMusicSourceExtractor.HttpTextResponse(200, sampleHtml)
                } else {
                    AppleMusicSourceExtractor.HttpTextResponse(404, null)
                }
            },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://music.apple.com/us/playlist/today-hits/pl.123",
            canonicalUrl = "https://music.apple.com/us/playlist/today-hits/pl.123",
            provider = MigrationProvider.APPLE_MUSIC,
            targetType = TargetType.PLAYLIST,
            targetId = "pl.123",
            storefront = "us",
        )

        val payload = extractor.extractPlaylist(link)
        assertEquals(1, payload.tracks.size)
        assertEquals("SSR Track", payload.tracks[0].title)
        assertEquals(PartialExtractionReason.APPLE_JWT_UNAVAILABLE, payload.partialWarning)
    }

    @Test(expected = UnsupportedProfileException::class)
    fun extractProfilePlaylists_rejectsAppleMusicProfiles() = runTest {
        val extractor = AppleMusicSourceExtractor(httpClient = null)
        extractor.extractProfilePlaylists(
            ResolvedExternalLink(
                originalUrl = "https://music.apple.com/profile/alice",
                canonicalUrl = "https://music.apple.com/profile/alice",
                provider = MigrationProvider.APPLE_MUSIC,
                targetType = TargetType.UNSUPPORTED_PROFILE,
                targetId = "alice",
            )
        )
    }
}
