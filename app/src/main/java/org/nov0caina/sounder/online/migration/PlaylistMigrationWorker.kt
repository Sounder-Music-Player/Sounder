package org.nov0caina.sounder.online.migration

import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.nov0caina.sounder.MainActivity
import org.nov0caina.sounder.R
import org.nov0caina.sounder.image.PlaylistCoverManager
import org.nov0caina.sounder.music.MusicRepository
import org.nov0caina.sounder.online.innertube.InnerTubeClient
import org.nov0caina.sounder.online.model.OnlineSong
import org.nov0caina.sounder.online.model.OnlineTrack
import timber.log.Timber as L

@EntryPoint
@InstallIn(SingletonComponent::class)
interface PlaylistMigrationWorkerEntryPoint {
    fun innerTubeClient(): InnerTubeClient
    fun musicRepository(): MusicRepository
    fun okHttpClient(): OkHttpClient
    fun migrationReportStore(): MigrationReportStore
}

class MigrationNetworkInterruptedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Pure Kotlin migration coordinator decoupled from Android/WorkManager so cancellation, backoff,
 * concurrency limits, cross-playlist deduplication, and report persistence are directly testable
 * on the JVM.
 */
class PlaylistMigrationRunner(
    private val matcher: AtvTrackMatcher,
    private val reportStore: MigrationReportStore,
    private val commitPlaylist: suspend (
        playlistName: String,
        targetPlaylistName: String?,
        tracks: List<OnlineTrack>,
        coverUrl: String?,
        sourceKey: String?,
        conflictResolution: PlaylistConflictResolution,
    ) -> String,
    private val maxConcurrency: Int = 3,
    private val httpSemaphore: Semaphore = Semaphore(maxConcurrency.coerceAtLeast(1)),
    private val pacingDelayMs: Long = 120L,
    private val progressThrottleMs: Long = 400L,
    private val initialBackoffMs: Long = 500L,
    private val maxRetries: Int = 3,
    private val networkCircuitBreakerThreshold: Int = 5,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val isCancelled: () -> Boolean = { false },
    private val onProgress: suspend (MigrationReport) -> Unit = {},
) {
    suspend fun run(
        jobId: String,
        payloads: List<ImportedPlaylistPayload>,
        payloadPath: String? = null,
    ): MigrationReport {
        val createdAt = clockMs()
        val totalTracks = payloads.sumOf { it.tracks.size }
        val resolvedCounter = AtomicInteger(0)
        val consecutiveNetworkErrors = AtomicInteger(0)
        val lastProgressEmitMs = AtomicLong(0L)
        val playlistReports = mutableListOf<MigrationPlaylistReport>()
        val allEntries = mutableListOf<MigrationTrackReportEntry>()
        val firstPayload = payloads.firstOrNull()

        var report = MigrationReport(
            jobId = jobId,
            status = MigrationJobStatus.RUNNING,
            createdAtMs = createdAt,
            updatedAtMs = createdAt,
            currentPlaylistName = firstPayload?.targetPlaylistName?.takeIf { it.isNotBlank() } ?: firstPayload?.title,
            sourceProvider = firstPayload?.sourceProvider,
            payloadPath = payloadPath,
            totalTracks = totalTracks,
        )
        reportStore.saveReport(report)
        onProgress(report)

        var wasCancelled = false
        try {
            for (payload in payloads) {
                if (isCancelled()) {
                    wasCancelled = true
                    break
                }
                val results = arrayOfNulls<AtvTrackMatcher.TrackMatchResult>(payload.tracks.size)
                if (payload.tracks.isNotEmpty()) {
                    val nextIndex = AtomicInteger(0)
                    val workerCount = maxConcurrency.coerceAtLeast(1).coerceAtMost(payload.tracks.size)
                    coroutineScope {
                        repeat(workerCount) {
                            launch {
                                while (true) {
                                    val idx = nextIndex.getAndIncrement()
                                    if (idx >= payload.tracks.size) break
                                    if (isCancelled()) throw CancellationException("Migration cancelled")
                                    val match = matchWithBackoff(payload.tracks[idx], consecutiveNetworkErrors)
                                    results[idx] = match
                                    if (pacingDelayMs > 0L && match.performedNetworkCall) {
                                        delayFn(pacingDelayMs)
                                    }
                                    val done = resolvedCounter.incrementAndGet()
                                    val now = clockMs()
                                    val lastEmit = lastProgressEmitMs.get()
                                    val shouldEmit = done == totalTracks || (now - lastEmit) >= progressThrottleMs
                                    if (shouldEmit && lastProgressEmitMs.compareAndSet(lastEmit, now)) {
                                        val liveReport = report.copy(
                                            updatedAtMs = now,
                                            currentPlaylistName = payload.title,
                                            resolvedTracks = done,
                                        )
                                        reportStore.updateLiveProgress(liveReport)
                                        onProgress(liveReport)
                                    }
                                }
                            }
                        }
                    }
                }
                val playlistResults = results.filterNotNull()

                // Preserve exact source order for accepted HIGH and MEDIUM ATV tracks,
                // deduplicating by video ID so in-memory playlist and Room DB stay 1:1.
                val acceptedTracks = playlistResults.mapNotNull { it.matchedTrack }.distinctBy { it.id }
                val safeCoverUrl = PlaylistCoverPolicy.resolvePersistableCoverUrl(
                    provider = payload.sourceProvider,
                    sourceUrl = payload.sourceUrl,
                    coverUrl = payload.coverUrl,
                )
                val finalPlaylistName =
                    if (acceptedTracks.isNotEmpty()) {
                        commitPlaylist(
                            payload.title,
                            payload.targetPlaylistName,
                            acceptedTracks,
                            safeCoverUrl,
                            payload.sourceKey,
                            payload.conflictResolution,
                        )
                    } else {
                        payload.targetPlaylistName ?: payload.title
                    }

                var imported = 0
                var medium = 0
                var unmatched = 0
                for ((idx, res) in playlistResults.withIndex()) {
                    when (res.confidence) {
                        MatchConfidence.HIGH -> imported++
                        MatchConfidence.MEDIUM -> {
                            imported++
                            medium++
                        }
                        MatchConfidence.UNMATCHED -> unmatched++
                    }
                    allEntries.add(
                        MigrationTrackReportEntry(
                            id = "${jobId}_${playlistReports.size}_$idx",
                            playlistName = finalPlaylistName,
                            sourceTitle = res.candidate.title,
                            sourceArtist = res.candidate.artist,
                            sourceAlbum = res.candidate.album,
                            sourceDurationMs = res.candidate.durationMs,
                            confidence = res.confidence,
                            matchedTrack = res.matchedTrack,
                            alternatives = res.alternatives,
                            reason = res.reason,
                        )
                    )
                }

                playlistReports.add(
                    MigrationPlaylistReport(
                        playlistName = finalPlaylistName,
                        sourceProvider = payload.sourceProvider,
                        totalSourceTracks = payload.tracks.size,
                        importedCount = imported,
                        mediumCount = medium,
                        unmatchedCount = unmatched,
                        partialWarning = payload.partialWarning,
                    )
                )

                report = report.copy(
                    updatedAtMs = clockMs(),
                    currentPlaylistName = finalPlaylistName,
                    resolvedTracks = resolvedCounter.get(),
                    importedCount = allEntries.count { it.matchedTrack != null },
                    mediumCount = allEntries.count { it.confidence == MatchConfidence.MEDIUM },
                    unmatchedCount = allEntries.count { it.confidence == MatchConfidence.UNMATCHED },
                    playlists = playlistReports.toList(),
                    entries = allEntries.toList(),
                )
                reportStore.saveReport(report)
                onProgress(report)
            }
        } catch (e: MigrationNetworkInterruptedException) {
            throw e
        } catch (_: CancellationException) {
            wasCancelled = true
        }

        val hasPartialWarning = playlistReports.any { it.partialWarning != null }
        val finalStatus = when {
            wasCancelled -> MigrationJobStatus.CANCELLED
            hasPartialWarning || allEntries.any { it.confidence == MatchConfidence.UNMATCHED } -> MigrationJobStatus.PARTIAL
            else -> MigrationJobStatus.COMPLETED
        }
        val finalReport = report.copy(
            status = finalStatus,
            payloadPath = null,
            updatedAtMs = clockMs(),
            resolvedTracks = resolvedCounter.get(),
            importedCount = allEntries.count { it.matchedTrack != null },
            mediumCount = allEntries.count { it.confidence == MatchConfidence.MEDIUM },
            unmatchedCount = allEntries.count { it.confidence == MatchConfidence.UNMATCHED },
            playlists = playlistReports.toList(),
            entries = allEntries.toList(),
        )
        reportStore.saveReport(finalReport)
        onProgress(finalReport)
        return finalReport
    }

    private suspend fun matchWithBackoff(
        candidate: ImportedTrackCandidate,
        consecutiveNetworkErrors: AtomicInteger,
    ): AtvTrackMatcher.TrackMatchResult {
        var attempt = 0
        var backoffMs = initialBackoffMs
        while (true) {
            try {
                val res =
                    if (!candidate.ytVideoId.isNullOrBlank() && candidate.isAtv == true) {
                        matcher.match(candidate)
                    } else {
                        httpSemaphore.withPermit { matcher.match(candidate) }
                    }
                if (res.performedNetworkCall) consecutiveNetworkErrors.set(0)
                return res
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt++
                if (attempt > maxRetries) {
                    if (e is IOException) {
                        val streak = consecutiveNetworkErrors.incrementAndGet()
                        if (streak >= networkCircuitBreakerThreshold) {
                            throw MigrationNetworkInterruptedException(
                                "Network unavailable after $streak consecutive failures",
                                e,
                            )
                        }
                    }
                    L.w(e, "ATV matching exhausted retries for %s - %s", candidate.artist, candidate.title)
                    return AtvTrackMatcher.TrackMatchResult(
                        candidate = candidate,
                        confidence = MatchConfidence.UNMATCHED,
                        matchedTrack = null,
                        reason = "ATV_NOT_FOUND",
                        performedNetworkCall = true,
                    )
                }
                delayFn(backoffMs)
                backoffMs *= 2
            }
        }
    }
}

/**
 * Coordinates draining all queued migration jobs across up to [maxLanes] parallel playlist lanes
 * sharing one strict global HTTP permit pool ([globalHttpPermits]) and one [AtvTrackMatcher]
 * session cache.
 */
class MigrationQueueCoordinator(
    private val matcher: AtvTrackMatcher,
    private val reportStore: MigrationReportStore,
    private val commitPlaylist: suspend (
        playlistName: String,
        targetPlaylistName: String?,
        tracks: List<OnlineTrack>,
        coverUrl: String?,
        sourceKey: String?,
        conflictResolution: PlaylistConflictResolution,
    ) -> String,
    private val maxLanes: Int = 2,
    private val globalHttpPermits: Int = 4,
    private val pacingDelayMs: Long = 120L,
    private val progressThrottleMs: Long = 400L,
    private val initialBackoffMs: Long = 500L,
    private val maxRetries: Int = 3,
    private val networkCircuitBreakerThreshold: Int = 5,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val isWorkerStopped: () -> Boolean = { false },
    private val onJobProgress: suspend (MigrationReport) -> Unit = {},
) {
    data class CoordinatorOutcome(
        val completedReports: List<MigrationReport>,
        val hasPausedForNetwork: Boolean,
        val hasLibraryRetryNeeded: Boolean,
    )

    suspend fun drainAll(): CoordinatorOutcome {
        val sharedSemaphore = Semaphore(globalHttpPermits.coerceAtLeast(1))
        val completed = java.util.Collections.synchronizedList(mutableListOf<MigrationReport>())
        val pausedForNetwork = java.util.concurrent.atomic.AtomicBoolean(false)
        val libraryRetryNeeded = java.util.concurrent.atomic.AtomicBoolean(false)
        val lanes = maxLanes.coerceIn(1, 2)

        coroutineScope {
            repeat(lanes) {
                launch {
                    while (!isWorkerStopped()) {
                        val claimed = reportStore.claimNextQueuedJob() ?: break
                        val jobId = claimed.jobId
                        val payloadFile = claimed.payloadPath?.let(::File)
                        if (payloadFile == null || !payloadFile.exists()) {
                            val failed = claimed.copy(
                                status = MigrationJobStatus.FAILED,
                                payloadPath = null,
                                updatedAtMs = clockMs(),
                                errorMessage = "Migration payload missing",
                            )
                            reportStore.saveReport(failed)
                            completed.add(failed)
                            continue
                        }
                        if (reportStore.isJobCancelled(jobId)) {
                            reportStore.deletePayloadFile(payloadFile)
                            reportStore.clearJobCancelled(jobId)
                            val cancelled = claimed.copy(
                                status = MigrationJobStatus.CANCELLED,
                                payloadPath = null,
                                updatedAtMs = clockMs(),
                            )
                            reportStore.saveReport(cancelled)
                            completed.add(cancelled)
                            continue
                        }

                        val payloads = try {
                            reportStore.readPayloads(payloadFile)
                        } catch (e: Exception) {
                            reportStore.deletePayloadFile(payloadFile)
                            val failed = claimed.copy(
                                status = MigrationJobStatus.FAILED,
                                payloadPath = null,
                                updatedAtMs = clockMs(),
                                errorMessage = e.message,
                            )
                            reportStore.saveReport(failed)
                            completed.add(failed)
                            continue
                        }
                        if (payloads.isEmpty()) {
                            reportStore.deletePayloadFile(payloadFile)
                            val failed = claimed.copy(
                                status = MigrationJobStatus.FAILED,
                                payloadPath = null,
                                updatedAtMs = clockMs(),
                                errorMessage = "No tracks in migration payload",
                            )
                            reportStore.saveReport(failed)
                            completed.add(failed)
                            continue
                        }

                        val runner = PlaylistMigrationRunner(
                            matcher = matcher,
                            reportStore = reportStore,
                            commitPlaylist = commitPlaylist,
                            maxConcurrency = globalHttpPermits.coerceAtLeast(1).coerceAtMost(3),
                            httpSemaphore = sharedSemaphore,
                            pacingDelayMs = pacingDelayMs,
                            progressThrottleMs = progressThrottleMs,
                            initialBackoffMs = initialBackoffMs,
                            maxRetries = maxRetries,
                            networkCircuitBreakerThreshold = networkCircuitBreakerThreshold,
                            delayFn = delayFn,
                            clockMs = clockMs,
                            isCancelled = { isWorkerStopped() || reportStore.isJobCancelled(jobId) },
                            onProgress = onJobProgress,
                        )

                        try {
                            val result = runner.run(jobId, payloads, payloadPath = payloadFile.absolutePath)
                            if (result.status == MigrationJobStatus.CANCELLED && isWorkerStopped() && !reportStore.isJobCancelled(jobId)) {
                                // Worker stopped by OS while job was not explicitly cancelled: keep payload so it can resume.
                                val paused = result.copy(
                                    status = MigrationJobStatus.PAUSED_NETWORK,
                                    payloadPath = payloadFile.absolutePath,
                                    updatedAtMs = clockMs(),
                                )
                                reportStore.saveReport(paused)
                                completed.add(paused)
                            } else {
                                reportStore.deletePayloadFile(payloadFile)
                                reportStore.clearJobCancelled(jobId)
                                completed.add(result)
                            }
                        } catch (e: MigrationNetworkInterruptedException) {
                            // Preserve payload so WorkManager retry or user Retry resumes cleanly.
                            val latest = reportStore.loadReport(jobId) ?: claimed
                            val paused = latest.copy(
                                status = MigrationJobStatus.PAUSED_NETWORK,
                                payloadPath = payloadFile.absolutePath,
                                updatedAtMs = clockMs(),
                                errorMessage = e.message,
                            )
                            reportStore.saveReport(paused)
                            pausedForNetwork.set(true)
                            completed.add(paused)
                        } catch (e: IllegalStateException) {
                            // Library became unavailable during commit; preserve payload and ask WorkManager to retry.
                            val latest = reportStore.loadReport(jobId) ?: claimed
                            val requeued = latest.copy(
                                status = MigrationJobStatus.QUEUED,
                                payloadPath = payloadFile.absolutePath,
                                updatedAtMs = clockMs(),
                                errorMessage = e.message,
                            )
                            reportStore.saveReport(requeued)
                            libraryRetryNeeded.set(true)
                            break
                        }
                    }
                }
            }
        }

        return CoordinatorOutcome(
            completedReports = completed.toList(),
            hasPausedForNetwork = pausedForNetwork.get(),
            hasLibraryRetryNeeded = libraryRetryNeeded.get(),
        )
    }
}

/**
 * WorkManager foreground worker draining queued external playlist migrations across up to 2
 * parallel lanes sharing a strict global HTTP permit budget, with zero automatic audio downloads.
 */
class PlaylistMigrationWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val entryPoint = EntryPointAccessors.fromApplication(
        context.applicationContext,
        PlaylistMigrationWorkerEntryPoint::class.java,
    )
    private val notificationManager = NotificationManagerCompat.from(context)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val reportStore = entryPoint.migrationReportStore()
        val musicRepository = entryPoint.musicRepository()
        val okHttpClient = entryPoint.okHttpClient()
        val matcher = AtvTrackMatcher(entryPoint.innerTubeClient())

        ensureNotificationChannel()
        val initialTitle = context.getString(R.string.notif_migration_title)
        try {
            setForeground(createForegroundInfo(initialTitle, context.getString(R.string.msg_migration_preparing), 0, 0))
        } catch (_: Exception) {
            // Best-effort foreground promotion on Android 12+ edge cases.
        }

        // Backward-compatibility: register legacy direct WorkData job if not yet in multi-job store.
        val legacyJobId = inputData.getString(KEY_JOB_ID)
        val legacyPayloadPath = inputData.getString(KEY_PAYLOAD_PATH)
        if (!legacyJobId.isNullOrBlank() && !legacyPayloadPath.isNullOrBlank()) {
            val legacyFile = File(legacyPayloadPath)
            val existing = reportStore.loadReport(legacyJobId)
            if (existing == null && legacyFile.exists()) {
                val payloads = runCatching { reportStore.readPayloads(legacyFile) }.getOrDefault(emptyList())
                if (payloads.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val first = payloads.first()
                    reportStore.saveReport(
                        MigrationReport(
                            jobId = legacyJobId,
                            status = MigrationJobStatus.QUEUED,
                            createdAtMs = now,
                            updatedAtMs = now,
                            currentPlaylistName = first.targetPlaylistName?.takeIf { it.isNotBlank() } ?: first.title,
                            sourceProvider = first.sourceProvider,
                            payloadPath = legacyPayloadPath,
                            totalTracks = payloads.sumOf { it.tracks.size },
                        )
                    )
                }
            }
        }

        if (!reportStore.hasQueuedJobs()) {
            return@withContext Result.success()
        }

        // Wait resiliently for MusicRepository.library initialization so background commits never fail prematurely.
        if (musicRepository.library == null) {
            musicRepository.requestIndex(withCache = true)
            var waitedMs = 0L
            while (musicRepository.library == null && waitedMs < LIBRARY_READY_TIMEOUT_MS && !isStopped) {
                delay(LIBRARY_POLL_INTERVAL_MS)
                waitedMs += LIBRARY_POLL_INTERVAL_MS
            }
            if (musicRepository.library == null) {
                if (isStopped) return@withContext Result.retry()
                return@withContext if (runAttemptCount < MAX_WORK_ATTEMPTS) {
                    L.w("Music library unavailable for migration queue; scheduling retry")
                    Result.retry()
                } else {
                    Result.failure()
                }
            }
        }

        val maxLanes = computeAllowedLanes(context)
        val lastForegroundUpdateMs = AtomicLong(0L)
        val coordinator = MigrationQueueCoordinator(
            matcher = matcher,
            reportStore = reportStore,
            commitPlaylist = { requestedName, targetPlaylistName, tracks, coverUrl, sourceKey, conflictResolution ->
                val currentLibrary = musicRepository.library
                    ?: throw IllegalStateException("Music library unavailable during commit")
                val onlineSongs = tracks.map { track ->
                    OnlineSong(track, Uri.parse("https://www.youtube.com/watch?v=${track.id}"))
                }
                val existing = targetPlaylistName?.takeIf { it.isNotBlank() }?.let { target ->
                    currentLibrary.playlists.find { it.name.raw.equals(target, ignoreCase = true) }
                }
                val finalName = when {
                    existing != null && conflictResolution == PlaylistConflictResolution.REPLACE_EXISTING -> {
                        musicRepository.rewritePlaylist(existing, onlineSongs)
                        if (!coverUrl.isNullOrBlank()) {
                            trySaveCoverArtwork(okHttpClient, existing.name.raw, coverUrl)
                        }
                        existing.name.raw
                    }
                    existing != null && conflictResolution == PlaylistConflictResolution.MERGE_NEW_ONLY -> {
                        val existingTrackIds = musicRepository.getOnlineTracksForPlaylist(existing.name.raw)
                            .map { it.onlineTrack.id }
                            .toSet()
                        val newSongs = onlineSongs.filter { it.onlineTrack.id !in existingTrackIds }
                        if (newSongs.isNotEmpty()) {
                            musicRepository.addToPlaylist(newSongs, existing)
                        }
                        existing.name.raw
                    }
                    !targetPlaylistName.isNullOrBlank() && conflictResolution != PlaylistConflictResolution.CREATE_NEW -> {
                        val safeName = makeUniquePlaylistName(
                            targetPlaylistName,
                            currentLibrary.playlists.map { it.name.raw }.toSet(),
                        )
                        musicRepository.createPlaylist(safeName, onlineSongs)
                        if (!coverUrl.isNullOrBlank()) {
                            trySaveCoverArtwork(okHttpClient, safeName, coverUrl)
                        }
                        safeName
                    }
                    else -> {
                        val uniqueName = makeUniquePlaylistName(
                            requestedName,
                            currentLibrary.playlists.map { it.name.raw }.toSet(),
                        )
                        musicRepository.createPlaylist(uniqueName, onlineSongs)
                        if (!coverUrl.isNullOrBlank()) {
                            trySaveCoverArtwork(okHttpClient, uniqueName, coverUrl)
                        }
                        uniqueName
                    }
                }
                reportStore.recordImportedSource(sourceKey, finalName)
                finalName
            },
            maxLanes = maxLanes,
            globalHttpPermits = GLOBAL_HTTP_PERMITS,
            isWorkerStopped = { isStopped },
            onJobProgress = { progress ->
                val allReports = reportStore.reports.value
                val running = allReports.filter { it.status == MigrationJobStatus.RUNNING }
                val queued = allReports.count { it.status == MigrationJobStatus.QUEUED }
                val aggregateResolved = running.sumOf { it.resolvedTracks }
                val aggregateTotal = running.sumOf { it.totalTracks }.coerceAtLeast(progress.totalTracks)
                val title = when {
                    running.size > 1 -> context.getString(R.string.fmt_migration_banner_multi, running.size)
                    else -> progress.currentPlaylistName ?: initialTitle
                }
                val content = if (queued > 0) {
                    context.getString(
                        R.string.fmt_migration_notif_with_queued,
                        aggregateResolved,
                        aggregateTotal,
                        queued,
                    )
                } else {
                    context.getString(R.string.notif_migration_progress, aggregateResolved, aggregateTotal)
                }
                setProgress(
                    workDataOf(
                        KEY_JOB_ID to progress.jobId,
                        KEY_RESOLVED to progress.resolvedTracks,
                        KEY_TOTAL to progress.totalTracks,
                    )
                )
                val now = System.currentTimeMillis()
                val lastFg = lastForegroundUpdateMs.get()
                val shouldUpdateFg = progress.resolvedTracks == progress.totalTracks || (now - lastFg) >= 750L
                if (shouldUpdateFg && lastForegroundUpdateMs.compareAndSet(lastFg, now)) {
                    try {
                        setForeground(createForegroundInfo(title, content, aggregateResolved, aggregateTotal))
                    } catch (_: Exception) {
                        // Best-effort notification update.
                    }
                }
            },
        )

        val outcome = coordinator.drainAll()

        if (outcome.hasLibraryRetryNeeded) {
            return@withContext if (runAttemptCount < MAX_WORK_ATTEMPTS) Result.retry() else Result.failure()
        }
        val finishedCount = outcome.completedReports.count {
            it.status == MigrationJobStatus.COMPLETED || it.status == MigrationJobStatus.PARTIAL
        }
        if (finishedCount > 0) {
            val totalImported = outcome.completedReports.sumOf { it.importedCount }
            val totalUnmatched = outcome.completedReports.sumOf { it.unmatchedCount }
            showCompletionNotification(totalImported, totalUnmatched)
        }
        if (outcome.hasPausedForNetwork) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    private fun computeAllowedLanes(ctx: Context): Int {
        val powerSave = runCatching {
            (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
        }.getOrDefault(false)
        val lowRam = runCatching {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        return if (powerSave || lowRam) 1 else 2
    }

    private fun createOpenMigrationCenterPendingIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_MIGRATION_CENTER, true)
        }
        return PendingIntent.getActivity(
            context,
            NOTIFICATION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun trySaveCoverArtwork(client: OkHttpClient, playlistName: String, coverUrl: String) {
        try {
            val request = Request.Builder().url(coverUrl).get().build()
            val bytes = client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.bytes() else null
            } ?: return
            if (bytes.isEmpty()) return
            PlaylistCoverManager.saveCoverBytes(context.filesDir, playlistName, bytes)
        } catch (e: Exception) {
            L.w(e, "Optional playlist cover download failed for %s", playlistName)
        }
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.notif_migration_channel_name))
            .build()
        notificationManager.createNotificationChannel(channel)
    }

    private fun createForegroundInfo(
        title: String,
        content: String,
        progress: Int,
        max: Int,
    ): ForegroundInfo {
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(id)
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sounder_24)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(createOpenMigrationCenterPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, max == 0)
            .addAction(0, context.getString(R.string.lbl_cancel), cancelIntent)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun showCompletionNotification(importedCount: Int, unmatchedCount: Int) {
        val title = context.getString(R.string.notif_migration_done_title)
        val content = context.getString(
            R.string.notif_migration_done_summary,
            importedCount,
            unmatchedCount,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sounder_24)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(createOpenMigrationCenterPendingIntent())
            .setAutoCancel(true)
            .build()
        try {
            notificationManager.notify(NOTIFICATION_ID + 1, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS may not be granted.
        }
    }

    companion object {
        const val CHANNEL_ID = "sounder_playlist_migration"
        const val WORK_NAME = "sounder_external_playlist_migration"
        const val EXTRA_OPEN_MIGRATION_CENTER = "org.nov0caina.sounder.extra.OPEN_MIGRATION_CENTER"
        const val KEY_JOB_ID = "job_id"
        const val KEY_PAYLOAD_PATH = "payload_path"
        const val KEY_RESOLVED = "resolved"
        const val KEY_TOTAL = "total"
        const val GLOBAL_HTTP_PERMITS = 4
        private const val NOTIFICATION_ID = 4401
        private const val NOTIFICATION_REQUEST_CODE = 4402
        private const val LIBRARY_READY_TIMEOUT_MS = 30_000L
        private const val LIBRARY_POLL_INTERVAL_MS = 250L
        private const val MAX_WORK_ATTEMPTS = 5
        private const val MAX_PLAYLIST_NAME_LENGTH = 120
        private val CONTROL_AND_SLASH_REGEX = Regex("""[\\/\p{Cntrl}]+""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        fun isMigrationActive(context: Context): Boolean =
            runCatching {
                WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(WORK_NAME)
                    .get()
                    .any {
                        it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.BLOCKED
                    }
            }.getOrDefault(false)

        fun enqueue(
            context: Context,
            reportStore: MigrationReportStore,
            payloads: List<ImportedPlaylistPayload>,
        ): String {
            val jobId = UUID.randomUUID().toString()
            reportStore.enqueueJob(jobId, payloads)
            ensureWorkerRunning(context)
            return jobId
        }

        fun ensureWorkerRunning(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<PlaylistMigrationWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun resumeQueue(context: Context) {
            ensureWorkerRunning(context)
        }

        internal fun sanitizePlaylistName(raw: String): String {
            val cleaned = raw
                .replace(CONTROL_AND_SLASH_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .trimStart('.')
                .trim()
            if (cleaned.isBlank()) return "Imported Playlist"
            return if (cleaned.length > MAX_PLAYLIST_NAME_LENGTH) {
                cleaned.take(MAX_PLAYLIST_NAME_LENGTH).trim()
            } else {
                cleaned
            }
        }

        internal fun makeUniquePlaylistName(baseName: String, existingNames: Set<String>): String {
            val trimmed = sanitizePlaylistName(baseName)
            val lowerExisting = existingNames.mapTo(HashSet(existingNames.size + 1)) { it.lowercase() }
            lowerExisting.add("favorites")
            if (trimmed.lowercase() !in lowerExisting) return trimmed
            var counter = 2
            while ("$trimmed ($counter)".lowercase() in lowerExisting) {
                counter++
            }
            return "$trimmed ($counter)"
        }
    }
}
