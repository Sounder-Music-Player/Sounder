package org.nov0caina.sounder.online.migration

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalLinkRouterTest {

    @Test
    fun extractFirstUrl_handlesShareMessages() {
        val raw = "Check out my playlist on Spotify! https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc123."
        assertEquals(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc123",
            ExternalLinkRouter.extractFirstUrl(raw),
        )
        assertNull(ExternalLinkRouter.extractFirstUrl("Artist - Song without a link"))
    }

    @Test
    fun resolve_shortLinksFollowRedirectsToCanonicalTarget() = runTest {
        val redirects = mapOf(
            "https://spotify.link/abc123" to "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=xyz",
            "https://dzr.page.link/def456" to "https://www.deezer.com/es/playlist/908622995",
            "https://youtu.be/foo" to "https://music.youtube.com/playlist?list=PL123456",
        )
        val router = ExternalLinkRouter(
            httpClient = null,
            redirectResolver = { url -> redirects[url] ?: url },
        )

        val spotify = router.resolve("https://spotify.link/abc123")
        assertEquals(MigrationProvider.SPOTIFY, spotify.provider)
        assertEquals(TargetType.PLAYLIST, spotify.targetType)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", spotify.targetId)

        val deezer = router.resolve("https://dzr.page.link/def456")
        assertEquals(MigrationProvider.DEEZER, deezer.provider)
        assertEquals(TargetType.PLAYLIST, deezer.targetType)
        assertEquals("908622995", deezer.targetId)

        val yt = router.resolve("https://youtu.be/foo")
        assertEquals(MigrationProvider.YOUTUBE_MUSIC, yt.provider)
        assertEquals(TargetType.PLAYLIST, yt.targetType)
        assertEquals("PL123456", yt.targetId)
    }

    @Test
    fun classify_recognizesPlaylistsAndProfilesAcrossSupportedProviders() {
        val router = ExternalLinkRouter(httpClient = null)

        val ytPlaylist = router.classify("https://music.youtube.com/playlist?list=RDCLAK5uy_test")
        assertEquals(MigrationProvider.YOUTUBE_MUSIC, ytPlaylist.provider)
        assertEquals(TargetType.PLAYLIST, ytPlaylist.targetType)
        assertEquals("RDCLAK5uy_test", ytPlaylist.targetId)

        val ytChannel = router.classify("https://music.youtube.com/channel/UC123456789")
        assertEquals(MigrationProvider.YOUTUBE_MUSIC, ytChannel.provider)
        assertEquals(TargetType.USER_PROFILE, ytChannel.targetType)
        assertEquals("UC123456789", ytChannel.targetId)

        val ytHandle = router.classify("https://www.youtube.com/@sounder_music")
        assertEquals(MigrationProvider.YOUTUBE_MUSIC, ytHandle.provider)
        assertEquals(TargetType.USER_PROFILE, ytHandle.targetType)
        assertEquals("@sounder_music", ytHandle.targetId)

        val dzProfile = router.classify("https://www.deezer.com/en/profile/2529")
        assertEquals(MigrationProvider.DEEZER, dzProfile.provider)
        assertEquals(TargetType.USER_PROFILE, dzProfile.targetType)
        assertEquals("2529", dzProfile.targetId)

        val spIntlPlaylist = router.classify("https://open.spotify.com/intl-es/playlist/4abcDEF123?si=1")
        assertEquals(MigrationProvider.SPOTIFY, spIntlPlaylist.provider)
        assertEquals(TargetType.PLAYLIST, spIntlPlaylist.targetType)
        assertEquals("4abcDEF123", spIntlPlaylist.targetId)

        val spEmbed = router.classify("https://open.spotify.com/embed/playlist/4abcDEF123")
        assertEquals(MigrationProvider.SPOTIFY, spEmbed.provider)
        assertEquals(TargetType.PLAYLIST, spEmbed.targetType)
        assertEquals("4abcDEF123", spEmbed.targetId)

        val spProfile = router.classify("https://open.spotify.com/user/alice_99")
        assertEquals(MigrationProvider.SPOTIFY, spProfile.provider)
        assertEquals(TargetType.USER_PROFILE, spProfile.targetType)
        assertEquals("alice_99", spProfile.targetId)

        val applePlaylist = router.classify("https://music.apple.com/mx/playlist/top-100/pl.u-123456789")
        assertEquals(MigrationProvider.APPLE_MUSIC, applePlaylist.provider)
        assertEquals(TargetType.PLAYLIST, applePlaylist.targetType)
        assertEquals("mx", applePlaylist.storefront)
        assertEquals("pl.u-123456789", applePlaylist.targetId)
    }

    @Test
    fun classify_rejectsAppleMusicProfilesAndExcludedProviders() {
        val router = ExternalLinkRouter(httpClient = null)

        val appleProfile = router.classify("https://music.apple.com/profile/johndoe")
        assertEquals(MigrationProvider.APPLE_MUSIC, appleProfile.provider)
        assertEquals(TargetType.UNSUPPORTED_PROFILE, appleProfile.targetType)

        val amazon = router.classify("https://music.amazon.com/playlists/B0123456")
        assertEquals(MigrationProvider.UNSUPPORTED, amazon.provider)
        assertEquals(TargetType.UNSUPPORTED_PROVIDER, amazon.targetType)
        assertEquals("Amazon Music", amazon.providerLabel)

        val tidal = router.classify("https://listen.tidal.com/playlist/abcd-1234")
        assertEquals(MigrationProvider.UNSUPPORTED, tidal.provider)
        assertEquals(TargetType.UNSUPPORTED_PROVIDER, tidal.targetType)
        assertEquals("Tidal", tidal.providerLabel)
    }

    @Test
    fun classify_detectsYouTubePrivateListsAndDynamicMixesWhileKeepingRdclakPlaylists() {
        val router = ExternalLinkRouter(httpClient = null)

        assertEquals(
            TargetType.PRIVATE_PLAYLIST,
            router.classify("https://music.youtube.com/playlist?list=LM").targetType,
        )
        assertEquals(
            TargetType.PRIVATE_PLAYLIST,
            router.classify("https://www.youtube.com/playlist?list=WL").targetType,
        )
        assertEquals(
            TargetType.PRIVATE_PLAYLIST,
            router.classify("https://www.youtube.com/playlist?list=LL").targetType,
        )
        assertEquals(
            TargetType.DYNAMIC_MIX,
            router.classify("https://music.youtube.com/watch?v=abc&list=RDAMVMabc").targetType,
        )
        assertEquals(
            TargetType.DYNAMIC_MIX,
            router.classify("https://www.youtube.com/playlist?list=RDMM").targetType,
        )
        assertEquals(
            TargetType.PLAYLIST,
            router.classify("https://music.youtube.com/playlist?list=RDCLAK5uy_official").targetType,
        )
        assertEquals(
            "YOUTUBE_MUSIC:PL123",
            ExternalLinkRouter.buildSourceKey(MigrationProvider.YOUTUBE_MUSIC, "VLPL123"),
        )
    }
}
