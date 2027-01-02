package org.nov0caina.sounder.online.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CsvAndTextSourceExtractorTest {

    private val extractor = CsvAndTextSourceExtractor()

    @Test
    fun parse_exportifyCsvHandlesQuotesDurationAndIsrc() {
        val csv =
            "Track Name,Artist Name(s),Album Name,Duration (ms),ISRC\n" +
                "\"Blinding Lights\",\"The Weeknd\",\"After Hours\",200040,USUG11904206\n" +
                "\"Hello, \"\"World\"\"\",\"Artist A;Artist B\",\"My, Album\",185000,GB1234567890"

        val payload = extractor.parse(csv, "Exportify Favorites")
        assertEquals("Exportify Favorites", payload.title)
        assertEquals(2, payload.tracks.size)
        assertEquals("Blinding Lights", payload.tracks[0].title)
        assertEquals("The Weeknd", payload.tracks[0].artist)
        assertEquals("After Hours", payload.tracks[0].album)
        assertEquals(200_040L, payload.tracks[0].durationMs)
        assertEquals("USUG11904206", payload.tracks[0].isrc)
        assertEquals("Hello, \"World\"", payload.tracks[1].title)
        assertEquals("Artist A,Artist B", payload.tracks[1].artist)
        assertEquals("My, Album", payload.tracks[1].album)
    }

    @Test
    fun parse_googleTakeoutCsvPreservesVideoIdAsUnverifiedAtv() {
        val csv = """
            Video ID,Song Title,Album Title,Artist Name 1,Artist Name 2
            dQw4w9WgXcQ,Never Gonna Give You Up,Whenever You Need Somebody,Rick Astley,
        """.trimIndent()

        val payload = extractor.parse(csv, "Takeout")
        assertEquals(1, payload.tracks.size)
        assertEquals("dQw4w9WgXcQ", payload.tracks[0].ytVideoId)
        assertEquals("Never Gonna Give You Up", payload.tracks[0].title)
        assertEquals("Rick Astley", payload.tracks[0].artist)
        assertNull(payload.tracks[0].isAtv)
    }

    @Test
    fun parse_semicolonTuneMyMusicCsv() {
        val csv = """
            Track name;Artist name;Album;ISRC;Duration
            Creep;Radiohead;Pablo Honey;GBAYE9200070;3:58
        """.trimIndent()

        val payload = extractor.parse(csv, "TMM")
        assertEquals(1, payload.tracks.size)
        assertEquals("Creep", payload.tracks[0].title)
        assertEquals("Radiohead", payload.tracks[0].artist)
        assertEquals(238_000L, payload.tracks[0].durationMs)
        assertEquals("GBAYE9200070", payload.tracks[0].isrc)
    }

    @Test
    fun parse_extInfM3u8AndPlainTextLines() {
        val m3u = """
            #EXTM3U
            #EXTINF:210,Daft Punk - One More Time
            /music/one_more_time.mp3
            #EXTINF:195,Justice - D.A.N.C.E.
            /music/dance.mp3
        """.trimIndent()
        val m3uPayload = extractor.parse(m3u, "M3U List")
        assertEquals(2, m3uPayload.tracks.size)
        assertEquals("One More Time", m3uPayload.tracks[0].title)
        assertEquals("Daft Punk", m3uPayload.tracks[0].artist)
        assertEquals(210_000L, m3uPayload.tracks[0].durationMs)

        val text = """
            1. Coldplay - Yellow
            Radiohead – Karma Police
            Arctic Monkeys — Do I Wanna Know?
        """.trimIndent()
        val textPayload = extractor.parse(text, "Notes")
        assertEquals(3, textPayload.tracks.size)
        assertEquals("Yellow", textPayload.tracks[0].title)
        assertEquals("Coldplay", textPayload.tracks[0].artist)
        assertEquals("Karma Police", textPayload.tracks[1].title)
        assertEquals("Arctic Monkeys", textPayload.tracks[2].artist)
    }

    @Test
    fun parse_capsAt5000TracksWithWarning() {
        val lines = (1..5005).joinToString("\n") { "Artist $it - Song $it" }
        val payload = extractor.parse(lines, "Huge Text")
        assertEquals(5000, payload.tracks.size)
        assertEquals(PartialExtractionReason.TRACK_LIMIT_5000, payload.partialWarning)
        assertEquals(0, payload.tracks.first().position)
        assertEquals(4999, payload.tracks.last().position)
    }
}
