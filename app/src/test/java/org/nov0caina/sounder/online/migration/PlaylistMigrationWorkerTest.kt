package org.nov0caina.sounder.online.migration

import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.online.model.OnlineTrack

class PlaylistMigrationWorkerTest {

    private fun newStore(): MigrationReportStore {
        val base = Files.createTempDirectory("sounder_mig_test").toFile()
        base.deleteOnExit()
        return MigrationReportStore(base.resolve("payloads"), base.resolve("reports"))
    }

    @Test
    fun runner_deduplicatesOverlappingTracksAndPersistsReportAndOrder() = runTest {
        val store = newStore()
        var searchCount = 0
        val matcher = AtvTrackMatcher(searchAtvSongs = { query ->
            searchCount++
            when {
                query.contains("Alpha") -> listOf(OnlineTrack("v_a", "Alpha", "Artist A", null, 180_000L, null, isStudioTrack = true))
                query.contains("Beta") -> listOf(OnlineTrack("v_b", "Beta", "Artist B", null, 190_000L, null, isStudioTrack = true))
                else -> emptyList()
            }
        })
        val committed = linkedMapOf<String, List<String>>()
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, tracks, _, _, _ ->
                committed[name] = tracks.map { it.id }
                name
            },
            maxConcurrency = 1,
            pacingDelayMs = 0L,
            delayFn = {},
        )

        val payloads = listOf(
            ImportedPlaylistPayload(
                title = "List 1",
                sourceProvider = MigrationProvider.DEEZER,
                sourceUrl = null,
                coverUrl = null,
                tracks = listOf(
                    ImportedTrackCandidate(0, "Alpha", "Artist A", durationMs = 180_000L),
                    ImportedTrackCandidate(1, "Beta", "Artist B", durationMs = 190_000L),
                ),
            ),
            ImportedPlaylistPayload(
                title = "List 2",
                sourceProvider = MigrationProvider.DEEZER,
                sourceUrl = null,
                coverUrl = null,
                tracks = listOf(
                    ImportedTrackCandidate(0, "Beta", "Artist B", durationMs = 190_000L),
                    ImportedTrackCandidate(1, "Missing", "Ghost", durationMs = 200_000L),
                ),
            ),
        )

        val report = runner.run("job1", payloads)
        assertEquals(MigrationJobStatus.PARTIAL, report.status)
        assertEquals(listOf("v_a", "v_b"), committed["List 1"])
        assertEquals(listOf("v_b"), committed["List 2"])
        // Alpha + Beta + Missing (+ fallback for Missing) -> Beta only resolved once across both lists!
        assertTrue(searchCount <= 4)

        val reloaded = store.loadReport("job1")
        assertNotNull(reloaded)
        assertEquals(3, reloaded!!.importedCount)
        assertEquals(1, reloaded.unmatchedCount)
        assertEquals(2, reloaded.playlists.size)
    }

    @Test
    fun runner_retriesTransientErrorsWithExponentialBackoff() = runTest {
        val store = newStore()
        var attempts = 0
        val delays = mutableListOf<Long>()
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            attempts++
            if (attempts == 1) throw IOException("HTTP 429")
            listOf(OnlineTrack("v_ok", "Song", "Artist", null, 180_000L, null, isStudioTrack = true))
        })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxConcurrency = 1,
            pacingDelayMs = 0L,
            initialBackoffMs = 250L,
            delayFn = { ms -> delays.add(ms) },
        )

        val report = runner.run(
            "job_retry",
            listOf(
                ImportedPlaylistPayload(
                    title = "Retry List",
                    sourceProvider = MigrationProvider.SPOTIFY,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(ImportedTrackCandidate(0, "Song", "Artist", durationMs = 180_000L)),
                )
            ),
        )
        assertEquals(2, attempts)
        assertEquals(listOf(250L), delays)
        assertEquals(MigrationJobStatus.COMPLETED, report.status)
        assertEquals(1, report.importedCount)
    }

    @Test
    fun runner_stopsCleanlyOnCancellation() = runTest {
        val store = newStore()
        var cancelled = false
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            cancelled = true
            listOf(OnlineTrack("v_1", "Song 1", "Artist", null, 180_000L, null, isStudioTrack = true))
        })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxConcurrency = 1,
            pacingDelayMs = 0L,
            isCancelled = { cancelled },
            delayFn = {},
        )
        val report = runner.run(
            "job_cancel",
            listOf(
                ImportedPlaylistPayload("P1", MigrationProvider.CSV_TEXT, null, null, listOf(ImportedTrackCandidate(0, "Song 1", "Artist"))),
                ImportedPlaylistPayload("P2", MigrationProvider.CSV_TEXT, null, null, listOf(ImportedTrackCandidate(0, "Song 2", "Artist"))),
            ),
        )
        assertEquals(MigrationJobStatus.CANCELLED, report.status)
    }

    @Test
    fun payloadRoundTrip_preservesAllFields() {
        val store = newStore()
        val original = listOf(
            ImportedPlaylistPayload(
                title = "Favorites",
                sourceProvider = MigrationProvider.APPLE_MUSIC,
                sourceUrl = "https://music.apple.com/us/playlist/fav/pl.1",
                coverUrl = "https://img/cover.jpg",
                tracks = listOf(
                    ImportedTrackCandidate(
                        0, "Song", "Artist", "Album", 200_000L, "US123", "vid1", true,
                        artworkUrl = "https://lh3.googleusercontent.com/art=w544-h544-l90-rj",
                    )
                ),
                partialWarning = PartialExtractionReason.APPLE_JWT_UNAVAILABLE,
                targetPlaylistName = "My Target",
                sourceKey = "APPLE_MUSIC:pl.1",
                conflictResolution = PlaylistConflictResolution.MERGE_NEW_ONLY,
            )
        )
        val file = store.writePayloads("roundtrip", original)
        val parsed = store.readPayloads(file)
        assertEquals(original, parsed)
    }

    @Test
    fun runner_skipsPacingAndThrottlesProgressForLargeDirectAtvPlaylist() = runTest {
        val store = newStore()
        val tracks = (0 until 2500).map { i ->
            ImportedTrackCandidate(
                position = i,
                title = "Track $i",
                artist = "Artist $i",
                durationMs = 180_000L,
                ytVideoId = "atv_$i",
                isAtv = true,
            )
        }
        var delayCalls = 0
        var progressCalls = 0
        var fakeClock = 1_000L
        val committed = linkedMapOf<String, List<String>>()
        val matcher = AtvTrackMatcher(searchAtvSongs = { emptyList() })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, resolved, _, _, _ ->
                committed[name] = resolved.map { it.id }
                name
            },
            maxConcurrency = 3,
            pacingDelayMs = 120L,
            progressThrottleMs = 500L,
            delayFn = { delayCalls++ },
            clockMs = {
                fakeClock += 1L
                fakeClock
            },
            onProgress = { progressCalls++ },
        )

        val report = runner.run(
            "job_huge_atv",
            listOf(
                ImportedPlaylistPayload(
                    title = "Huge YT Playlist",
                    sourceProvider = MigrationProvider.YOUTUBE_MUSIC,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = tracks,
                )
            ),
        )

        assertEquals(0, delayCalls)
        assertTrue("Expected throttled progress calls <= 20, got $progressCalls", progressCalls <= 20)
        assertEquals(MigrationJobStatus.COMPLETED, report.status)
        assertEquals(2500, report.importedCount)
        assertEquals((0 until 2500).map { "atv_$it" }, committed["Huge YT Playlist"])
    }

    @Test
    fun runner_appliesPacingOnlyForNetworkSearches() = runTest {
        val store = newStore()
        val delays = mutableListOf<Long>()
        val matcher = AtvTrackMatcher(searchAtvSongs = {
            listOf(OnlineTrack("v_up", "Non ATV", "Artist", null, 180_000L, null, isStudioTrack = true))
        })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxConcurrency = 1,
            pacingDelayMs = 120L,
            delayFn = { ms -> delays.add(ms) },
        )

        val report = runner.run(
            "job_mixed_pacing",
            listOf(
                ImportedPlaylistPayload(
                    title = "Mixed",
                    sourceProvider = MigrationProvider.YOUTUBE_MUSIC,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(
                        ImportedTrackCandidate(0, "Direct 1", "Artist 1", ytVideoId = "atv_1", isAtv = true),
                        ImportedTrackCandidate(1, "Direct 2", "Artist 2", ytVideoId = "atv_2", isAtv = true),
                        ImportedTrackCandidate(2, "Non ATV", "Artist", durationMs = 180_000L, ytVideoId = "omv_1", isAtv = false),
                    ),
                )
            ),
        )

        assertEquals(listOf(120L), delays)
        assertEquals(3, report.importedCount)
    }

    @Test
    fun runner_deduplicatesDuplicateTrackIdsWithinSamePlaylistPreservingOrder() = runTest {
        val store = newStore()
        val committed = linkedMapOf<String, List<String>>()
        val matcher = AtvTrackMatcher(searchAtvSongs = { emptyList() })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, resolved, _, _, _ ->
                committed[name] = resolved.map { it.id }
                name
            },
            maxConcurrency = 2,
            pacingDelayMs = 0L,
            delayFn = {},
        )

        val report = runner.run(
            "job_dedup_same_pl",
            listOf(
                ImportedPlaylistPayload(
                    title = "With Dupes",
                    sourceProvider = MigrationProvider.YOUTUBE_MUSIC,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(
                        ImportedTrackCandidate(0, "A", "Art", ytVideoId = "id_a", isAtv = true),
                        ImportedTrackCandidate(1, "B", "Art", ytVideoId = "id_b", isAtv = true),
                        ImportedTrackCandidate(2, "A dup", "Art", ytVideoId = "id_a", isAtv = true),
                        ImportedTrackCandidate(3, "C", "Art", ytVideoId = "id_c", isAtv = true),
                        ImportedTrackCandidate(4, "B dup", "Art", ytVideoId = "id_b", isAtv = true),
                    ),
                )
            ),
        )

        assertEquals(MigrationJobStatus.COMPLETED, report.status)
        assertEquals(listOf("id_a", "id_b", "id_c"), committed["With Dupes"])
    }

    @Test
    fun sourceRegistry_detectsRenamedPlaylistAndIgnoresFavoritesTitleCollision() {
        val store = newStore()
        store.recordImportedSource("YOUTUBE_MUSIC:PL_99", "Road Trip Renamed")
        assertEquals(
            "Road Trip Renamed",
            store.resolveExistingConflict(
                sourceKey = "YOUTUBE_MUSIC:PL_99",
                requestedTitle = "Road Trip",
                existingPlaylistNames = listOf("Favorites", "Road Trip Renamed"),
            ),
        )
        assertEquals(
            "Workout",
            store.resolveExistingConflict(
                sourceKey = "DEEZER:123",
                requestedTitle = "workout",
                existingPlaylistNames = listOf("Workout"),
            ),
        )
        assertEquals(
            null,
            store.resolveExistingConflict(
                sourceKey = null,
                requestedTitle = "Favorites",
                existingPlaylistNames = listOf("Favorites"),
            ),
        )
    }

    @Test
    fun reportStore_compactsHighConfidenceEntriesAndAdjustsImportedCountDelta() {
        val store = newStore()
        val entries = listOf(
            MigrationTrackReportEntry(
                id = "e1", playlistName = "P", sourceTitle = "H", sourceArtist = "A",
                confidence = MatchConfidence.HIGH,
                matchedTrack = OnlineTrack("v1", "H", "A", null, 180_000L, null, isStudioTrack = true),
            ),
            MigrationTrackReportEntry(
                id = "e2", playlistName = "P", sourceTitle = "M", sourceArtist = "A",
                confidence = MatchConfidence.MEDIUM,
                matchedTrack = OnlineTrack("v2", "M", "A", null, 180_000L, null, isStudioTrack = true),
            ),
            MigrationTrackReportEntry(
                id = "e3", playlistName = "P", sourceTitle = "U", sourceArtist = "A",
                confidence = MatchConfidence.UNMATCHED,
                matchedTrack = null,
            ),
        )
        store.saveReport(
            MigrationReport(
                jobId = "compact1", status = MigrationJobStatus.PARTIAL,
                createdAtMs = 1L, updatedAtMs = 1L,
                totalTracks = 3, resolvedTracks = 3, importedCount = 2, mediumCount = 1, unmatchedCount = 1,
                entries = entries,
            )
        )
        val reloaded = store.loadReport("compact1")!!
        // HIGH entries omitted on disk, actionable MEDIUM/UNMATCHED preserved, counts intact
        assertEquals(2, reloaded.entries.size)
        assertEquals(2, reloaded.importedCount)

        // Resolving UNMATCHED adds +1 to importedCount
        val afterAdd = store.markEntryResolved(
            "compact1", "e3",
            replacementTrack = OnlineTrack("v3", "U", "A", null, 180_000L, null, isStudioTrack = true),
        )!!
        assertEquals(3, afterAdd.importedCount)
        assertEquals(0, afterAdd.unmatchedCount)

        // Removing MEDIUM subtracts -1 from importedCount
        val afterRemove = store.markEntryResolved("compact1", "e2", replacementTrack = null, removed = true)!!
        assertEquals(2, afterRemove.importedCount)
        assertEquals(0, afterRemove.mediumCount)
    }

    @Test
    fun reportStore_markInterruptedIfRunningConvertsZombieReportToCancelled() {
        val store = newStore()
        store.saveReport(
            MigrationReport(
                jobId = "zombie1", status = MigrationJobStatus.RUNNING,
                createdAtMs = 1L, updatedAtMs = 1L, totalTracks = 100, resolvedTracks = 40,
            )
        )
        val reconciled = store.markInterruptedIfRunning("zombie1")!!
        assertEquals(MigrationJobStatus.CANCELLED, reconciled.status)
    }

    @Test
    fun sanitizeAndMakeUniquePlaylistName_handlesReservedFavoritesAndLongSpecialChars() {
        assertEquals("My Mix", PlaylistMigrationWorker.sanitizePlaylistName("..  My/Mix\\ \n "))
        assertEquals("Imported Playlist", PlaylistMigrationWorker.sanitizePlaylistName("   /\\  "))
        assertEquals(120, PlaylistMigrationWorker.sanitizePlaylistName("a".repeat(200)).length)
        assertEquals("Favorites (2)", PlaylistMigrationWorker.makeUniquePlaylistName("Favorites", emptySet()))
    }

    @Test
    fun runner_triggersNetworkCircuitBreakerAfterConsecutiveIOExceptions() = runTest {
        val store = newStore()
        val matcher = AtvTrackMatcher(searchAtvSongs = { throw IOException("No network") })
        val runner = PlaylistMigrationRunner(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxConcurrency = 1,
            pacingDelayMs = 0L,
            maxRetries = 0,
            networkCircuitBreakerThreshold = 3,
            delayFn = {},
        )
        var threw = false
        try {
            runner.run(
                "net_fail",
                listOf(
                    ImportedPlaylistPayload(
                        title = "NetFail",
                        sourceProvider = MigrationProvider.DEEZER,
                        sourceUrl = null,
                        coverUrl = null,
                        tracks = (1..10).map { ImportedTrackCandidate(it, "Song $it", "Artist $it") },
                    )
                ),
            )
        } catch (_: MigrationNetworkInterruptedException) {
            threw = true
        }
        assertTrue("Expected MigrationNetworkInterruptedException circuit breaker", threw)
    }

    @Test
    fun coverPolicy_rejectsYouTubeVideoFramesAndNonEditorialCollages() {
        val lh3Url = "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"
        val ytimgUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        val ggphtUrl = "https://yt3.ggpht.com/collage-example=s800"
        val deezerUrl = "https://cdn-images.dzcdn.net/images/playlist/123/1000x1000.jpg"

        // Non-editorial YouTube Music playlist (PL...) must NOT save collage cover.
        assertEquals(
            null,
            PlaylistCoverPolicy.resolvePersistableCoverUrl(
                MigrationProvider.YOUTUBE_MUSIC,
                "https://music.youtube.com/playlist?list=PLRBp0Fe2GpgnIh0AiYKh7o7HnYAej-5ph",
                lh3Url,
            ),
        )
        // Official verified editorial RDCLAK... playlist on lh3 IS allowed.
        assertEquals(
            lh3Url,
            PlaylistCoverPolicy.resolvePersistableCoverUrl(
                MigrationProvider.YOUTUBE_MUSIC,
                "https://music.youtube.com/playlist?list=RDCLAK5uy_example123",
                lh3Url,
            ),
        )
        // Video thumbnails and ggpht auto-collages are ALWAYS rejected.
        assertEquals(
            null,
            PlaylistCoverPolicy.resolvePersistableCoverUrl(
                MigrationProvider.YOUTUBE_MUSIC,
                "https://music.youtube.com/playlist?list=RDCLAK5uy_example123",
                ytimgUrl,
            ),
        )
        assertEquals(
            null,
            PlaylistCoverPolicy.resolvePersistableCoverUrl(
                MigrationProvider.YOUTUBE_MUSIC,
                "https://music.youtube.com/playlist?list=RDCLAK5uy_example123",
                ggphtUrl,
            ),
        )
        // Deezer/Spotify/Apple Music official square HD covers are preserved.
        assertEquals(
            deezerUrl,
            PlaylistCoverPolicy.resolvePersistableCoverUrl(
                MigrationProvider.DEEZER,
                "https://www.deezer.com/playlist/908622995",
                deezerUrl,
            ),
        )
    }

    @Test
    fun queueCoordinator_enqueuesVisibleQueuedJobsAndRunsTwoLanesWithSharedHttpBudget() = runTest {
        val store = newStore()
        val (fileA, queuedA) = store.enqueueJob(
            "job_a",
            listOf(
                ImportedPlaylistPayload(
                    title = "List A",
                    sourceProvider = MigrationProvider.DEEZER,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(ImportedTrackCandidate(0, "Alpha", "Artist A")),
                )
            ),
        )
        val (fileB, queuedB) = store.enqueueJob(
            "job_b",
            listOf(
                ImportedPlaylistPayload(
                    title = "List B",
                    sourceProvider = MigrationProvider.SPOTIFY,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(ImportedTrackCandidate(0, "Beta", "Artist B")),
                )
            ),
        )
        assertEquals(MigrationJobStatus.QUEUED, queuedA.status)
        assertEquals(MigrationJobStatus.QUEUED, queuedB.status)
        assertEquals(2, store.reports.value.count { it.status == MigrationJobStatus.QUEUED })

        val activeRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val maxObserved = java.util.concurrent.atomic.AtomicInteger(0)
        val matcher = AtvTrackMatcher(searchAtvSongs = { query ->
            val now = activeRequests.incrementAndGet()
            maxObserved.accumulateAndGet(now, ::maxOf)
            try {
                kotlinx.coroutines.delay(10)
                listOf(OnlineTrack("v_$query", query, "Artist", null, 180_000L, null, isStudioTrack = true))
            } finally {
                activeRequests.decrementAndGet()
            }
        })
        val coordinator = MigrationQueueCoordinator(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxLanes = 2,
            globalHttpPermits = 4,
            pacingDelayMs = 0L,
            delayFn = {},
        )
        val outcome = coordinator.drainAll()
        assertEquals(2, outcome.completedReports.size)
        assertTrue(maxObserved.get() <= 4)
        // Payload files must be cleaned up on completion.
        assertTrue(!fileA.exists())
        assertTrue(!fileB.exists())
    }

    @Test
    fun queueCoordinator_cancelsQueuedJobWithoutAffectingOtherJob() = runTest {
        val store = newStore()
        val (cancelFile, _) = store.enqueueJob(
            "job_cancel",
            listOf(
                ImportedPlaylistPayload(
                    title = "Skip Me",
                    sourceProvider = MigrationProvider.DEEZER,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(ImportedTrackCandidate(0, "Skip", "Artist")),
                )
            ),
        )
        val (keepFile, _) = store.enqueueJob(
            "job_keep",
            listOf(
                ImportedPlaylistPayload(
                    title = "Keep Me",
                    sourceProvider = MigrationProvider.DEEZER,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = listOf(ImportedTrackCandidate(0, "Keep", "Artist")),
                )
            ),
        )
        val cancelled = store.requestCancelJob("job_cancel")!!
        assertEquals(MigrationJobStatus.CANCELLED, cancelled.status)
        assertTrue(!cancelFile.exists())

        val matcher = AtvTrackMatcher(searchAtvSongs = {
            listOf(OnlineTrack("v_keep", "Keep", "Artist", null, 180_000L, null, isStudioTrack = true))
        })
        val coordinator = MigrationQueueCoordinator(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxLanes = 2,
            pacingDelayMs = 0L,
            delayFn = {},
        )
        coordinator.drainAll()
        assertEquals(MigrationJobStatus.COMPLETED, store.loadReport("job_keep")?.status)
        assertEquals(MigrationJobStatus.CANCELLED, store.loadReport("job_cancel")?.status)
        assertTrue(!keepFile.exists())
    }

    @Test
    fun queueCoordinator_pausesOnNetworkFailureAndAllowsRequeue() = runTest {
        val store = newStore()
        val (payloadFile, _) = store.enqueueJob(
            "job_net",
            listOf(
                ImportedPlaylistPayload(
                    title = "Offline List",
                    sourceProvider = MigrationProvider.DEEZER,
                    sourceUrl = null,
                    coverUrl = null,
                    tracks = (1..5).map { ImportedTrackCandidate(it, "Song $it", "Artist $it") },
                )
            ),
        )
        val matcher = AtvTrackMatcher(searchAtvSongs = { throw IOException("HTTP 429") })
        val coordinator = MigrationQueueCoordinator(
            matcher = matcher,
            reportStore = store,
            commitPlaylist = { name, _, _, _, _, _ -> name },
            maxLanes = 1,
            pacingDelayMs = 0L,
            maxRetries = 0,
            networkCircuitBreakerThreshold = 2,
            delayFn = {},
        )
        val outcome = coordinator.drainAll()
        assertTrue(outcome.hasPausedForNetwork)
        assertEquals(MigrationJobStatus.PAUSED_NETWORK, store.loadReport("job_net")?.status)
        // Payload must remain on disk while PAUSED_NETWORK so retry works!
        assertTrue(payloadFile.exists())
        assertTrue(store.requeueJob("job_net"))
        assertEquals(MigrationJobStatus.QUEUED, store.loadReport("job_net")?.status)
    }
}
