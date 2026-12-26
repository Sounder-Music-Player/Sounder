package org.nov0caina.sounder.online.ui

import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.nov0caina.sounder.online.model.OnlineAlbumSummary
import org.nov0caina.sounder.online.model.OnlineArtistSummary
import org.nov0caina.sounder.online.model.OnlineSearchSuggestionEntity
import org.nov0caina.sounder.online.model.OnlineTrack
import org.nov0caina.sounder.online.model.SearchQuerySuggestion

class DiscoverSuggestionsAdapterSwipeTest {

    private val sampleTrack = OnlineTrack(
        id = "song-1",
        title = "Yellow",
        artist = "Coldplay",
        album = "Parachutes",
        durationMs = 269_000L,
        artworkUrl = "https://example.com/yellow.jpg",
    )

    private val sampleArtist = OnlineArtistSummary(
        id = "artist-1",
        name = "Coldplay",
        avatarUrl = "https://example.com/coldplay.jpg",
    )

    private val sampleAlbum = OnlineAlbumSummary(
        id = "album-1",
        title = "Parachutes",
        year = "2000",
        coverUrl = "https://example.com/parachutes.jpg",
        artistName = "Coldplay",
        artistId = "artist-1",
    )

    private val mixedItems = listOf(
        DiscoverSuggestionItem.RecentHeader,
        DiscoverSuggestionItem.RecentQuery("coldplay"),
        DiscoverSuggestionItem.QueryPrediction(SearchQuerySuggestion("coldplay yellow")),
        DiscoverSuggestionItem.EntityDivider,
        DiscoverSuggestionItem.DirectEntity(OnlineSearchSuggestionEntity.Artist(sampleArtist)),
        DiscoverSuggestionItem.DirectEntity(OnlineSearchSuggestionEntity.Song(sampleTrack)),
        DiscoverSuggestionItem.DirectEntity(OnlineSearchSuggestionEntity.Album(sampleAlbum)),
    )

    @Test
    fun songAt_returnsTrackOnlyForDirectSongEntity() {
        assertEquals(sampleTrack, DiscoverSuggestionsAdapter.songAt(mixedItems, 5))
    }

    @Test
    fun songAt_returnsNullForNonSongSuggestionRows() {
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 0)) // RecentHeader
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 1)) // RecentQuery
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 2)) // QueryPrediction
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 3)) // EntityDivider
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 4)) // DirectEntity.Artist
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 6)) // DirectEntity.Album
    }

    @Test
    fun songAt_returnsNullForInvalidIndicesAndEmptyList() {
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, RecyclerView.NO_POSITION))
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, -1))
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, mixedItems.size))
        assertNull(DiscoverSuggestionsAdapter.songAt(mixedItems, 100))
        assertNull(DiscoverSuggestionsAdapter.songAt(emptyList(), 0))
    }
}
