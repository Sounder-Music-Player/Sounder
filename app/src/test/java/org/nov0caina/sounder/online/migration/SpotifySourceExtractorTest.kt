package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifySourceExtractorTest {

    private fun embedHtml(trackCount: Int, title: String = "My Mix"): String {
        val tracks = (1..trackCount).joinToString(",") { i ->
            """{"title":"Track $i","subtitle":"Artist $i","duration":${180_000 + i}}"""
        }
        return """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
              {"props":{"pageProps":{"state":{"data":{"entity":{
                "name":"$title",
                "coverArt":{"sources":[{"url":"https://img/300.jpg","width":300},{"url":"https://img/640.jpg","width":640}]},
                "trackList":[$tracks]
              }}}}}}
            </script>
            </body></html>
        """.trimIndent()
    }

    @Test
    fun extractPlaylist_under100TracksUsesTier1WithoutWebView() = runTest {
        var webViewCalled = false
        val extractor = SpotifySourceExtractor(
            httpClient = null,
            webViewPlaylistFallback = {
                webViewCalled = true
                SpotifyWebViewFallback.WebViewPlaylistResult(null, null, emptyList(), false)
            },
            httpGet = { embedHtml(25, "Short List") },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://open.spotify.com/playlist/abc",
            canonicalUrl = "https://open.spotify.com/playlist/abc",
            provider = MigrationProvider.SPOTIFY,
            targetType = TargetType.PLAYLIST,
            targetId = "abc",
        )

        val payload = extractor.extractPlaylist(link)
        assertFalse(webViewCalled)
        assertEquals("Short List", payload.title)
        assertEquals("https://img/640.jpg", payload.coverUrl)
        assertEquals(25, payload.tracks.size)
        assertNull(payload.partialWarning)
    }

    @Test
    fun extractPlaylist_at100TracksInvokesTier2AndReportsCapWarningIfBlocked() = runTest {
        var webViewCalled = false
        val extractor = SpotifySourceExtractor(
            httpClient = null,
            webViewPlaylistFallback = {
                webViewCalled = true
                SpotifyWebViewFallback.WebViewPlaylistResult(null, null, emptyList(), blockedByLoginOrChallenge = true)
            },
            httpGet = { embedHtml(100, "Huge Mix") },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://open.spotify.com/playlist/big",
            canonicalUrl = "https://open.spotify.com/playlist/big",
            provider = MigrationProvider.SPOTIFY,
            targetType = TargetType.PLAYLIST,
            targetId = "big",
        )

        val payload = extractor.extractPlaylist(link)
        assertTrue(webViewCalled)
        assertEquals(100, payload.tracks.size)
        assertEquals(PartialExtractionReason.SPOTIFY_LOGIN_OR_CHALLENGE, payload.partialWarning)
    }

    @Test
    fun extractProfilePlaylists_delegatesToTier2WebView() = runTest {
        val extractor = SpotifySourceExtractor(
            httpClient = null,
            webViewProfileFallback = {
                SpotifyWebViewFallback.WebViewProfileResult(
                    playlists = listOf(
                        ImportedPlaylistPreview("p1", "Workout", null, null, "https://open.spotify.com/playlist/p1", MigrationProvider.SPOTIFY)
                    ),
                    blockedByLoginOrChallenge = false,
                )
            },
        )
        val link = ResolvedExternalLink(
            originalUrl = "https://open.spotify.com/user/alice",
            canonicalUrl = "https://open.spotify.com/user/alice",
            provider = MigrationProvider.SPOTIFY,
            targetType = TargetType.USER_PROFILE,
            targetId = "alice",
        )
        val previews = extractor.extractProfilePlaylists(link)
        assertEquals(1, previews.size)
        assertEquals("Workout", previews[0].title)
    }
}
