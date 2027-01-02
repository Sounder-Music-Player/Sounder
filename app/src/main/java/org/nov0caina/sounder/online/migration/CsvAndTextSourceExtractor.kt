package org.nov0caina.sounder.online.migration

import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Universal fallback extractor supporting CSV exports (Exportify, TuneMyMusic, Soundiiz,
 * Google Takeout YouTube Music CSV with `Video ID`, and generic metadata headers), `#EXTINF`
 * M3U8 lines, and plain-text `Artist - Title` lists.
 */
@Singleton
class CsvAndTextSourceExtractor @Inject constructor() {

    fun parse(rawContent: String, suggestedPlaylistTitle: String = "Imported Playlist"): ImportedPlaylistPayload {
        val cleaned = rawContent.removePrefix("\uFEFF")
        val lines = cleaned.lineSequence().map { it.trimEnd('\r') }.toList()
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) {
            return ImportedPlaylistPayload(
                title = suggestedPlaylistTitle.ifBlank { "Imported Playlist" },
                sourceProvider = MigrationProvider.CSV_TEXT,
                sourceUrl = null,
                coverUrl = null,
                tracks = emptyList(),
            )
        }

        val firstLine = nonBlank.first()
        val tracks =
            when {
                nonBlank.any { it.startsWith("#EXTINF:", ignoreCase = true) } ->
                    parseExtInfM3u(nonBlank)
                looksLikeCsvHeader(firstLine) ->
                    parseCsv(cleaned)
                else ->
                    parsePlainText(nonBlank)
            }

        val hitLimit = tracks.size > MAX_TRACKS
        val cappedTracks = if (hitLimit) tracks.take(MAX_TRACKS) else tracks
        return ImportedPlaylistPayload(
            title = suggestedPlaylistTitle.trim().ifBlank { "Imported Playlist" },
            sourceProvider = MigrationProvider.CSV_TEXT,
            sourceUrl = null,
            coverUrl = null,
            tracks = cappedTracks.mapIndexed { idx, candidate -> candidate.copy(position = idx) },
            partialWarning = if (hitLimit) PartialExtractionReason.TRACK_LIMIT_5000 else null,
        )
    }

    internal fun parseCsv(content: String): List<ImportedTrackCandidate> {
        val delimiter = detectDelimiter(content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty())
        val rows = parseRfc4180Csv(content, delimiter)
        if (rows.size < 2) return emptyList()

        val headerNorm = rows.first().map { normalizeHeader(it) }
        val titleIdx = findColumn(headerNorm, TITLE_HEADERS)
        val artistIdx = findColumn(headerNorm, ARTIST_HEADERS)
        val artist2Idx = findColumn(headerNorm, ARTIST_2_HEADERS)
        val albumIdx = findColumn(headerNorm, ALBUM_HEADERS)
        val durationMsIdx = findColumn(headerNorm, DURATION_MS_HEADERS)
        val durationGenericIdx = findColumn(headerNorm, DURATION_GENERIC_HEADERS)
        val isrcIdx = findColumn(headerNorm, ISRC_HEADERS)
        val videoIdIdx = findColumn(headerNorm, VIDEO_ID_HEADERS)

        if (titleIdx < 0 && videoIdIdx < 0) return emptyList()

        val tracks = mutableListOf<ImportedTrackCandidate>()
        for (rowIdx in 1 until rows.size) {
            val row = rows[rowIdx]
            val title = row.getOrNull(titleIdx)?.trim().orEmpty()
            val primaryArtist = row.getOrNull(artistIdx)?.trim().orEmpty()
            val secondaryArtist = if (artist2Idx >= 0) row.getOrNull(artist2Idx)?.trim().orEmpty() else ""
            val artist = when {
                primaryArtist.isNotBlank() && secondaryArtist.isNotBlank() -> "$primaryArtist, $secondaryArtist"
                primaryArtist.isNotBlank() -> primaryArtist
                else -> secondaryArtist
            }.replace(';', ',')
            val videoId = if (videoIdIdx >= 0) row.getOrNull(videoIdIdx)?.trim()?.takeIf { it.isNotBlank() } else null

            if (title.isBlank() && videoId == null) continue
            if (artist.isBlank() && videoId == null) continue

            val album = if (albumIdx >= 0) row.getOrNull(albumIdx)?.trim()?.takeIf { it.isNotBlank() } else null
            val durationMs = parseDurationMs(
                msCell = if (durationMsIdx >= 0) row.getOrNull(durationMsIdx) else null,
                genericCell = if (durationGenericIdx >= 0) row.getOrNull(durationGenericIdx) else null,
            )
            val isrc = if (isrcIdx >= 0) row.getOrNull(isrcIdx)?.trim()?.takeIf { it.isNotBlank() } else null

            tracks.add(
                ImportedTrackCandidate(
                    position = tracks.size,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    isrc = isrc,
                    ytVideoId = videoId,
                    // Always unknown until verified as official ATV audio.
                    isAtv = null,
                )
            )
        }
        return tracks
    }

    internal fun parsePlainText(lines: List<String>): List<ImportedTrackCandidate> {
        val tracks = mutableListOf<ImportedTrackCandidate>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isBlank() || line.startsWith("#")) continue
            val stripped = LEADING_INDEX_REGEX.replace(line, "").trim()
            if (stripped.isBlank()) continue
            val separator = SEPARATORS.firstOrNull { stripped.contains(it) }
            if (separator != null) {
                val parts = stripped.split(separator, limit = 2)
                val left = parts[0].trim()
                val right = parts[1].trim()
                if (left.isNotBlank() && right.isNotBlank()) {
                    tracks.add(
                        ImportedTrackCandidate(
                            position = tracks.size,
                            title = right,
                            artist = left,
                        )
                    )
                }
            }
        }
        return tracks
    }

    internal fun parseExtInfM3u(lines: List<String>): List<ImportedTrackCandidate> {
        val tracks = mutableListOf<ImportedTrackCandidate>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXTINF:", ignoreCase = true)) continue
            val afterPrefix = line.substringAfter(':')
            val commaIdx = afterPrefix.indexOf(',')
            if (commaIdx < 0) continue
            val durationPart = afterPrefix.substring(0, commaIdx).trim().substringBefore(' ')
            val durationSec = durationPart.toLongOrNull()
            val durationMs = if (durationSec != null && durationSec > 0L) durationSec * 1000L else null
            val display = afterPrefix.substring(commaIdx + 1).trim()
            val separator = SEPARATORS.firstOrNull { display.contains(it) } ?: continue
            val artist = display.substringBefore(separator).trim()
            val title = display.substringAfter(separator).trim()
            if (title.isBlank() || artist.isBlank()) continue
            tracks.add(
                ImportedTrackCandidate(
                    position = tracks.size,
                    title = title,
                    artist = artist,
                    durationMs = durationMs,
                )
            )
        }
        return tracks
    }

    companion object {
        const val MAX_TRACKS = 5_000
        private val LEADING_INDEX_REGEX = Regex("""^\d+[\.)\-\s]+""")
        private val SEPARATORS = listOf(" - ", " – ", " — ", " | ")

        private val TITLE_HEADERS = setOf(
            "track name", "song title", "title", "track", "song", "name", "track title", "titulo", "cancion",
        )
        private val ARTIST_HEADERS = setOf(
            "artist name(s)", "artist name", "artist name 1", "artist", "artists", "artist(s)", "artista", "artistas",
        )
        private val ARTIST_2_HEADERS = setOf("artist name 2")
        private val ALBUM_HEADERS = setOf("album name", "album title", "album")
        private val DURATION_MS_HEADERS = setOf("duration (ms)", "duration_ms", "durationms", "length (ms)")
        private val DURATION_GENERIC_HEADERS = setOf("duration", "length", "duration (s)", "duration_sec")
        private val ISRC_HEADERS = setOf("isrc", "isrc code")
        private val VIDEO_ID_HEADERS = setOf("video id", "videoid", "video_id", "youtube video id")

        private fun normalizeHeader(raw: String): String =
            raw.removePrefix("\uFEFF").trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")

        private fun findColumn(headers: List<String>, aliases: Set<String>): Int =
            headers.indexOfFirst { it in aliases }

        internal fun detectDelimiter(firstLine: String): Char {
            val candidates = listOf(',', ';', '\t')
            return candidates.maxByOrNull { delim -> countOutsideQuotes(firstLine, delim) } ?: ','
        }

        private fun countOutsideQuotes(line: String, delimiter: Char): Int {
            var inQuotes = false
            var count = 0
            for (ch in line) {
                when (ch) {
                    '"' -> inQuotes = !inQuotes
                    delimiter -> if (!inQuotes) count++
                }
            }
            return count
        }

        private fun looksLikeCsvHeader(firstLine: String): Boolean {
            val delim = detectDelimiter(firstLine)
            if (countOutsideQuotes(firstLine, delim) == 0) return false
            val cells = parseRfc4180Csv(firstLine, delim).firstOrNull().orEmpty().map { normalizeHeader(it) }
            val hasTitle = findColumn(cells, TITLE_HEADERS) >= 0
            val hasArtist = findColumn(cells, ARTIST_HEADERS) >= 0
            val hasVideoId = findColumn(cells, VIDEO_ID_HEADERS) >= 0
            return (hasTitle && hasArtist) || hasVideoId
        }

        internal fun parseRfc4180Csv(content: String, delimiter: Char): List<List<String>> {
            val rows = mutableListOf<List<String>>()
            var currentRow = mutableListOf<String>()
            val currentField = StringBuilder()
            var inQuotes = false
            var i = 0
            val n = content.length
            while (i < n) {
                val c = content[i]
                if (inQuotes) {
                    if (c == '"') {
                        if (i + 1 < n && content[i + 1] == '"') {
                            currentField.append('"')
                            i++
                        } else {
                            inQuotes = false
                        }
                    } else {
                        currentField.append(c)
                    }
                } else {
                    when (c) {
                        '"' -> inQuotes = true
                        delimiter -> {
                            currentRow.add(currentField.toString())
                            currentField.setLength(0)
                        }
                        '\r' -> {
                            currentRow.add(currentField.toString())
                            currentField.setLength(0)
                            if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
                            currentRow = mutableListOf()
                            if (i + 1 < n && content[i + 1] == '\n') i++
                        }
                        '\n' -> {
                            currentRow.add(currentField.toString())
                            currentField.setLength(0)
                            if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
                            currentRow = mutableListOf()
                        }
                        else -> currentField.append(c)
                    }
                }
                i++
            }
            if (currentField.isNotEmpty() || currentRow.isNotEmpty()) {
                currentRow.add(currentField.toString())
                if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
            }
            return rows
        }

        private fun parseDurationMs(msCell: String?, genericCell: String?): Long? {
            msCell?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
            val raw = genericCell?.trim()?.takeIf { it.isNotBlank() } ?: return null
            if (raw.contains(':')) {
                val parts = raw.split(':').mapNotNull { it.trim().toLongOrNull() }
                return when (parts.size) {
                    2 -> (parts[0] * 60L + parts[1]) * 1000L
                    3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
                    else -> null
                }?.takeIf { it > 0L }
            }
            val numeric = raw.toLongOrNull()?.takeIf { it > 0L } ?: return null
            return if (numeric > 10_000L) numeric else numeric * 1000L
        }
    }
}
