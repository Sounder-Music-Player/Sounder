package org.nov0caina.sounder.online.migration

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.nov0caina.sounder.online.model.OnlineTrack
import timber.log.Timber as L

enum class MigrationJobStatus {
    QUEUED,
    RUNNING,
    PAUSED_NETWORK,
    COMPLETED,
    PARTIAL,
    CANCELLED,
    FAILED,
}

data class MigrationTrackReportEntry(
    val id: String,
    val playlistName: String,
    val sourceTitle: String,
    val sourceArtist: String,
    val sourceAlbum: String? = null,
    val sourceDurationMs: Long? = null,
    val confidence: MatchConfidence,
    val matchedTrack: OnlineTrack? = null,
    val alternatives: List<OnlineTrack> = emptyList(),
    val reason: String? = null,
    val resolvedByUser: Boolean = false,
)

data class MigrationPlaylistReport(
    val playlistName: String,
    val sourceProvider: MigrationProvider,
    val totalSourceTracks: Int,
    val importedCount: Int,
    val mediumCount: Int,
    val unmatchedCount: Int,
    val partialWarning: PartialExtractionReason? = null,
)

data class MigrationReport(
    val jobId: String,
    val status: MigrationJobStatus,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val currentPlaylistName: String? = null,
    val sourceProvider: MigrationProvider? = null,
    val payloadPath: String? = null,
    val totalTracks: Int = 0,
    val resolvedTracks: Int = 0,
    val importedCount: Int = 0,
    val mediumCount: Int = 0,
    val unmatchedCount: Int = 0,
    val playlists: List<MigrationPlaylistReport> = emptyList(),
    val entries: List<MigrationTrackReportEntry> = emptyList(),
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = status == MigrationJobStatus.RUNNING || status == MigrationJobStatus.QUEUED

    val reviewEntries: List<MigrationTrackReportEntry>
        get() = entries.filter { it.confidence == MatchConfidence.MEDIUM && !it.resolvedByUser }

    val unmatchedEntries: List<MigrationTrackReportEntry>
        get() = entries.filter { it.confidence == MatchConfidence.UNMATCHED && !it.resolvedByUser }
}

/**
 * Persists migration payload handoff files and live/completed [MigrationReport] state on device
 * without hitting WorkManager's 10 KB `Data` limit.
 */
@Singleton
open class MigrationReportStore(
    private val payloadDir: File,
    private val reportDir: File,
    preloadAsync: Boolean = false,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        payloadDir = File(context.cacheDir, "migrations"),
        reportDir = File(context.filesDir, "migrations"),
        preloadAsync = true,
    )

    private val ioLock = Any()
    private val cancelledJobIds = ConcurrentHashMap.newKeySet<String>()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _reports = MutableStateFlow<List<MigrationReport>>(emptyList())
    val reports: StateFlow<List<MigrationReport>> = _reports.asStateFlow()
    private val _latestReport = MutableStateFlow<MigrationReport?>(null)
    val latestReport: StateFlow<MigrationReport?> = _latestReport.asStateFlow()

    init {
        if (preloadAsync) {
            preloadScope.launch {
                val loaded = loadAllFromDisk()
                synchronized(ioLock) {
                    if (_reports.value.isEmpty() && loaded.isNotEmpty()) {
                        setReportsLocked(loaded)
                    } else if (loaded.isNotEmpty()) {
                        val existingIds = _reports.value.mapTo(HashSet()) { it.jobId }
                        val merged = _reports.value + loaded.filter { it.jobId !in existingIds }
                        setReportsLocked(merged)
                    }
                }
            }
        } else {
            val loaded = loadAllFromDisk()
            if (loaded.isNotEmpty()) {
                setReportsLocked(loaded)
            }
        }
    }

    private fun sortReports(items: List<MigrationReport>): List<MigrationReport> =
        items.sortedWith(
            compareBy<MigrationReport> { report ->
                when (report.status) {
                    MigrationJobStatus.RUNNING -> 0
                    MigrationJobStatus.QUEUED -> 1
                    MigrationJobStatus.PAUSED_NETWORK -> 2
                    else -> 3
                }
            }.thenByDescending { report ->
                if (report.status == MigrationJobStatus.QUEUED) -report.createdAtMs else report.updatedAtMs
            }
        )

    private fun setReportsLocked(items: List<MigrationReport>) {
        val sorted = sortReports(items)
        _reports.value = sorted
        _latestReport.value = sorted.firstOrNull { it.status == MigrationJobStatus.RUNNING }
            ?: sorted.firstOrNull { it.status == MigrationJobStatus.QUEUED }
            ?: sorted.firstOrNull()
    }

    private fun upsertReportInMemory(report: MigrationReport) {
        synchronized(ioLock) {
            val current = _reports.value
            val replaced = ArrayList<MigrationReport>(current.size + 1)
            var found = false
            for (existing in current) {
                if (existing.jobId == report.jobId) {
                    replaced.add(report)
                    found = true
                } else {
                    replaced.add(existing)
                }
            }
            if (!found) replaced.add(report)
            setReportsLocked(replaced)
        }
    }

    fun enqueueJob(jobId: String, payloads: List<ImportedPlaylistPayload>): Pair<File, MigrationReport> {
        val now = System.currentTimeMillis()
        val payloadFile = writePayloads(jobId, payloads)
        val first = payloads.firstOrNull()
        val queuedReport = MigrationReport(
            jobId = jobId,
            status = MigrationJobStatus.QUEUED,
            createdAtMs = now,
            updatedAtMs = now,
            currentPlaylistName = first?.targetPlaylistName?.takeIf { it.isNotBlank() } ?: first?.title,
            sourceProvider = first?.sourceProvider,
            payloadPath = payloadFile.absolutePath,
            totalTracks = payloads.sumOf { it.tracks.size },
        )
        clearJobCancelled(jobId)
        saveReport(queuedReport)
        return payloadFile to queuedReport
    }

    fun claimNextQueuedJob(): MigrationReport? {
        synchronized(ioLock) {
            val candidates = _reports.value.ifEmpty { loadAllFromDisk() }
            val next = candidates
                .filter { it.status == MigrationJobStatus.QUEUED && it.jobId !in cancelledJobIds }
                .minByOrNull { it.createdAtMs }
                ?: return null
            val claimed = next.copy(
                status = MigrationJobStatus.RUNNING,
                updatedAtMs = System.currentTimeMillis(),
            )
            persistReportLocked(claimed)
            return claimed
        }
    }

    fun hasQueuedJobs(): Boolean =
        _reports.value.any { it.status == MigrationJobStatus.QUEUED && it.jobId !in cancelledJobIds }

    fun requestCancelJob(jobId: String): MigrationReport? {
        cancelledJobIds.add(jobId)
        synchronized(ioLock) {
            val current = _reports.value.firstOrNull { it.jobId == jobId } ?: loadReport(jobId) ?: return null
            if (current.status == MigrationJobStatus.QUEUED || current.status == MigrationJobStatus.PAUSED_NETWORK) {
                current.payloadPath?.let { deletePayloadFile(File(it)) }
                val updated = current.copy(
                    status = MigrationJobStatus.CANCELLED,
                    payloadPath = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                persistReportLocked(updated)
                return updated
            }
            return current
        }
    }

    fun isJobCancelled(jobId: String): Boolean = jobId in cancelledJobIds

    fun clearJobCancelled(jobId: String) {
        cancelledJobIds.remove(jobId)
    }

    fun requeueJob(jobId: String): Boolean {
        synchronized(ioLock) {
            val current = _reports.value.firstOrNull { it.jobId == jobId } ?: loadReport(jobId) ?: return false
            if (current.status != MigrationJobStatus.PAUSED_NETWORK && current.status != MigrationJobStatus.FAILED) {
                return false
            }
            val pPath = current.payloadPath?.takeIf { it.isNotBlank() } ?: return false
            val file = File(pPath)
            if (!file.exists()) return false
            cancelledJobIds.remove(jobId)
            val updated = current.copy(
                status = MigrationJobStatus.QUEUED,
                updatedAtMs = System.currentTimeMillis(),
                errorMessage = null,
            )
            persistReportLocked(updated)
            return true
        }
    }

    fun deleteReport(jobId: String): Boolean {
        synchronized(ioLock) {
            val target = _reports.value.firstOrNull { it.jobId == jobId } ?: loadReport(jobId)
            if (target?.status == MigrationJobStatus.RUNNING) return false
            target?.payloadPath?.let { deletePayloadFile(File(it)) }
            val file = File(reportDir, "report_$jobId.json")
            val deleted = if (file.exists()) runCatching { file.delete() }.getOrDefault(false) else false
            val remaining = _reports.value.filterNot { it.jobId == jobId }
            setReportsLocked(remaining)
            return deleted || target != null
        }
    }

    fun reconcileZombieRunningJobs(isWorkerActive: Boolean) {
        if (isWorkerActive) return
        synchronized(ioLock) {
            val currentList = _reports.value.ifEmpty { loadAllFromDisk() }
            val now = System.currentTimeMillis()
            var changed = false
            val updatedList = currentList.map { report ->
                if (report.status == MigrationJobStatus.RUNNING) {
                    changed = true
                    val hasPayload = !report.payloadPath.isNullOrBlank() && File(report.payloadPath).exists()
                    val nextStatus = if (hasPayload) MigrationJobStatus.PAUSED_NETWORK else MigrationJobStatus.CANCELLED
                    val updated = report.copy(
                        status = nextStatus,
                        payloadPath = if (hasPayload) report.payloadPath else null,
                        updatedAtMs = now,
                    )
                    writeReportFileLocked(updated)
                    updated
                } else {
                    report
                }
            }
            if (changed) {
                setReportsLocked(updatedList)
            }
        }
    }

    fun writePayloads(jobId: String, payloads: List<ImportedPlaylistPayload>): File {
        synchronized(ioLock) {
            payloadDir.mkdirs()
            pruneStalePayloadsLocked()
            val file = File(payloadDir, "payload_$jobId.json")
            file.writeText(serializePayloads(payloads), Charsets.UTF_8)
            return file
        }
    }

    private fun pruneStalePayloadsLocked(maxAgeMs: Long = PAYLOAD_MAX_AGE_MS) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val activeIds = _reports.value
            .filter {
                it.status == MigrationJobStatus.QUEUED ||
                    it.status == MigrationJobStatus.RUNNING ||
                    it.status == MigrationJobStatus.PAUSED_NETWORK
            }
            .mapTo(HashSet()) { "payload_${it.jobId}.json" }
        payloadDir.listFiles { f -> f.isFile && f.name.startsWith("payload_") && f.name.endsWith(".json") }
            ?.forEach { file ->
                if (file.name !in activeIds && file.lastModified() in 1 until cutoff) {
                    runCatching { file.delete() }
                }
            }
    }

    fun readPayloads(file: File): List<ImportedPlaylistPayload> {
        if (!file.exists()) return emptyList()
        return deserializePayloads(file.readText(Charsets.UTF_8))
    }

    fun deletePayloadFile(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    fun updateLiveProgress(report: MigrationReport) {
        upsertReportInMemory(report)
    }

    fun saveReport(report: MigrationReport) {
        try {
            synchronized(ioLock) {
                persistReportLocked(report)
            }
        } catch (e: Exception) {
            L.w(e, "Failed to persist migration report %s", report.jobId)
        }
    }

    private fun writeReportFileLocked(report: MigrationReport) {
        reportDir.mkdirs()
        val reportFile = File(reportDir, "report_${report.jobId}.json")
        val tmpFile = File(reportDir, "report_${report.jobId}.json.tmp")
        val serialized = serializeReport(report)
        tmpFile.writeText(serialized, Charsets.UTF_8)
        if (!tmpFile.renameTo(reportFile)) {
            reportFile.writeText(serialized, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    private fun persistReportLocked(report: MigrationReport) {
        writeReportFileLocked(report)
        File(reportDir, LATEST_ID_FILE).writeText(report.jobId, Charsets.UTF_8)
        upsertReportInMemory(report)
        pruneOldReportsLocked(keepJobId = report.jobId)
    }

    private fun pruneOldReportsLocked(keepJobId: String, maxReports: Int = MAX_RETAINED_REPORTS) {
        val protectedNames = _reports.value
            .filter {
                it.status == MigrationJobStatus.QUEUED ||
                    it.status == MigrationJobStatus.RUNNING ||
                    it.status == MigrationJobStatus.PAUSED_NETWORK
            }
            .mapTo(HashSet()) { "report_${it.jobId}.json" }
        val reports = reportDir
            .listFiles { f -> f.isFile && f.name.startsWith("report_") && f.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        var keptHistory = 0
        val deletedIds = HashSet<String>()
        for (file in reports) {
            if (file.name == "report_$keepJobId.json" || file.name in protectedNames || keptHistory < maxReports) {
                if (file.name !in protectedNames) keptHistory++
            } else {
                val id = file.name.removePrefix("report_").removeSuffix(".json")
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deletedIds.add(id)
                }
            }
        }
        if (deletedIds.isNotEmpty()) {
            setReportsLocked(_reports.value.filterNot { it.jobId in deletedIds })
        }
    }

    fun loadAllFromDisk(): List<MigrationReport> {
        return try {
            val files = reportDir
                .listFiles { f -> f.isFile && f.name.startsWith("report_") && f.name.endsWith(".json") }
                ?: return emptyList()
            val list = ArrayList<MigrationReport>(files.size)
            for (file in files) {
                runCatching { deserializeReport(file.readText(Charsets.UTF_8)) }
                    .getOrNull()
                    ?.let(list::add)
            }
            sortReports(list)
        } catch (e: Exception) {
            L.w(e, "Failed to load migration reports")
            emptyList()
        }
    }

    fun recordImportedSource(sourceKey: String?, playlistName: String) {
        val key = sourceKey?.trim()?.takeIf { it.isNotBlank() } ?: return
        val name = playlistName.trim().takeIf { it.isNotBlank() } ?: return
        synchronized(ioLock) {
            try {
                reportDir.mkdirs()
                val file = File(reportDir, SOURCE_REGISTRY_FILE)
                val obj = if (file.exists()) {
                    runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
                } else {
                    JSONObject()
                }
                obj.put(key, name)
                val tmp = File(reportDir, "$SOURCE_REGISTRY_FILE.tmp")
                val serialized = obj.toString()
                tmp.writeText(serialized, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(serialized, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: Exception) {
                L.w(e, "Failed to record imported source key %s", key)
            }
        }
    }

    fun findImportedPlaylistName(sourceKey: String?): String? {
        val key = sourceKey?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return synchronized(ioLock) {
            try {
                val file = File(reportDir, SOURCE_REGISTRY_FILE)
                if (!file.exists()) return@synchronized null
                val obj = JSONObject(file.readText(Charsets.UTF_8))
                obj.optString(key).takeIf { it.isNotBlank() && it != "null" }
            } catch (_: Exception) {
                null
            }
        }
    }

    fun resolveExistingConflict(
        sourceKey: String?,
        requestedTitle: String,
        existingPlaylistNames: Collection<String>,
    ): String? {
        val existingByLower = existingPlaylistNames.associateBy { it.lowercase() }
        val recordedName = findImportedPlaylistName(sourceKey)
        if (recordedName != null) {
            existingByLower[recordedName.lowercase()]?.let { return it }
        }
        val sanitizedLower = PlaylistMigrationWorker.sanitizePlaylistName(requestedTitle).lowercase()
        if (sanitizedLower == "favorites") return null
        return existingByLower[sanitizedLower]
    }

    fun markInterruptedIfRunning(jobId: String): MigrationReport? {
        val current = loadReport(jobId) ?: _latestReport.value?.takeIf { it.jobId == jobId } ?: return null
        if (current.status != MigrationJobStatus.RUNNING) return current
        val updated = current.copy(
            status = MigrationJobStatus.CANCELLED,
            updatedAtMs = System.currentTimeMillis(),
        )
        saveReport(updated)
        return updated
    }

    fun loadReport(jobId: String): MigrationReport? {
        return try {
            val file = File(reportDir, "report_$jobId.json")
            if (!file.exists()) return null
            deserializeReport(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            L.w(e, "Failed to load migration report %s", jobId)
            null
        }
    }

    fun loadLatestFromDisk(): MigrationReport? {
        return try {
            val idFile = File(reportDir, LATEST_ID_FILE)
            if (!idFile.exists()) return null
            val id = idFile.readText(Charsets.UTF_8).trim()
            if (id.isBlank()) return null
            loadReport(id)
        } catch (_: Exception) {
            null
        }
    }

    fun markEntryResolved(
        jobId: String,
        entryId: String,
        replacementTrack: OnlineTrack?,
        removed: Boolean = false,
    ): MigrationReport? {
        val current = loadReport(jobId) ?: _latestReport.value?.takeIf { it.jobId == jobId } ?: return null
        val before = current.entries.firstOrNull { it.id == entryId } ?: return null
        val updatedEntries = current.entries.mapNotNull { entry ->
            if (entry.id != entryId) {
                entry
            } else if (removed) {
                null
            } else {
                entry.copy(
                    matchedTrack = replacementTrack ?: entry.matchedTrack,
                    confidence = if (replacementTrack != null) MatchConfidence.HIGH else entry.confidence,
                    resolvedByUser = true,
                )
            }
        }
        val deltaImported = when {
            removed && before.matchedTrack != null -> -1
            !removed && before.matchedTrack == null && replacementTrack != null -> 1
            else -> 0
        }
        val imported = (current.importedCount + deltaImported).coerceAtLeast(0)
        val medium = updatedEntries.count { it.confidence == MatchConfidence.MEDIUM && !it.resolvedByUser }
        val unmatched = updatedEntries.count { it.confidence == MatchConfidence.UNMATCHED && !it.resolvedByUser }
        val updated = current.copy(
            updatedAtMs = System.currentTimeMillis(),
            entries = updatedEntries,
            importedCount = imported,
            mediumCount = medium,
            unmatchedCount = unmatched,
        )
        saveReport(updated)
        return updated
    }

    companion object {
        private const val LATEST_ID_FILE = "latest_report_id"
        private const val SOURCE_REGISTRY_FILE = "source_registry.json"
        private const val MAX_RETAINED_REPORTS = 20
        private const val PAYLOAD_MAX_AGE_MS = 24L * 60L * 60L * 1000L

        internal fun serializePayloads(payloads: List<ImportedPlaylistPayload>): String {
            val arr = JSONArray()
            for (p in payloads) {
                arr.put(
                    JSONObject().apply {
                        put("title", p.title)
                        put("sourceProvider", p.sourceProvider.name)
                        if (p.sourceUrl != null) put("sourceUrl", p.sourceUrl)
                        if (p.coverUrl != null) put("coverUrl", p.coverUrl)
                        if (p.partialWarning != null) put("partialWarning", p.partialWarning.name)
                        if (p.targetPlaylistName != null) put("targetPlaylistName", p.targetPlaylistName)
                        if (p.sourceKey != null) put("sourceKey", p.sourceKey)
                        put("conflictResolution", p.conflictResolution.name)
                        val tracksArr = JSONArray()
                        for (t in p.tracks) {
                            tracksArr.put(
                                JSONObject().apply {
                                    put("position", t.position)
                                    put("title", t.title)
                                    put("artist", t.artist)
                                    if (t.album != null) put("album", t.album)
                                    if (t.durationMs != null) put("durationMs", t.durationMs)
                                    if (t.isrc != null) put("isrc", t.isrc)
                                    if (t.ytVideoId != null) put("ytVideoId", t.ytVideoId)
                                    if (t.isAtv != null) put("isAtv", t.isAtv)
                                    if (t.artworkUrl != null) put("artworkUrl", t.artworkUrl)
                                }
                            )
                        }
                        put("tracks", tracksArr)
                    }
                )
            }
            return arr.toString()
        }

        internal fun deserializePayloads(raw: String): List<ImportedPlaylistPayload> {
            val arr = JSONArray(raw)
            val result = mutableListOf<ImportedPlaylistPayload>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tracksArr = obj.optJSONArray("tracks") ?: JSONArray()
                val tracks = mutableListOf<ImportedTrackCandidate>()
                for (j in 0 until tracksArr.length()) {
                    val t = tracksArr.optJSONObject(j) ?: continue
                    tracks.add(
                        ImportedTrackCandidate(
                            position = t.optInt("position", j),
                            title = t.optString("title"),
                            artist = t.optString("artist"),
                            album = t.optString("album").takeIf { it.isNotBlank() && it != "null" },
                            durationMs = if (t.has("durationMs")) t.optLong("durationMs") else null,
                            isrc = t.optString("isrc").takeIf { it.isNotBlank() && it != "null" },
                            ytVideoId = t.optString("ytVideoId").takeIf { it.isNotBlank() && it != "null" },
                            isAtv = if (t.has("isAtv")) t.optBoolean("isAtv") else null,
                            artworkUrl = t.optString("artworkUrl").takeIf { it.isNotBlank() && it != "null" },
                        )
                    )
                }
                val provider = runCatching { MigrationProvider.valueOf(obj.optString("sourceProvider")) }
                    .getOrDefault(MigrationProvider.CSV_TEXT)
                val partial = obj.optString("partialWarning").takeIf { it.isNotBlank() }?.let { name ->
                    runCatching { PartialExtractionReason.valueOf(name) }.getOrNull()
                }
                val resolution = optStringOrNull(obj, "conflictResolution")?.let { name ->
                    runCatching { PlaylistConflictResolution.valueOf(name) }.getOrNull()
                } ?: PlaylistConflictResolution.CREATE_NEW
                result.add(
                    ImportedPlaylistPayload(
                        title = obj.optString("title", "Imported Playlist"),
                        sourceProvider = provider,
                        sourceUrl = obj.optString("sourceUrl").takeIf { it.isNotBlank() && it != "null" },
                        coverUrl = obj.optString("coverUrl").takeIf { it.isNotBlank() && it != "null" },
                        tracks = tracks,
                        partialWarning = partial,
                        targetPlaylistName = obj.optString("targetPlaylistName").takeIf { it.isNotBlank() && it != "null" },
                        sourceKey = optStringOrNull(obj, "sourceKey"),
                        conflictResolution = resolution,
                    )
                )
            }
            return result
        }

        internal fun serializeReport(report: MigrationReport): String {
            return JSONObject().apply {
                put("jobId", report.jobId)
                put("status", report.status.name)
                put("createdAtMs", report.createdAtMs)
                put("updatedAtMs", report.updatedAtMs)
                if (report.currentPlaylistName != null) put("currentPlaylistName", report.currentPlaylistName)
                if (report.sourceProvider != null) put("sourceProvider", report.sourceProvider.name)
                if (report.payloadPath != null) put("payloadPath", report.payloadPath)
                put("totalTracks", report.totalTracks)
                put("resolvedTracks", report.resolvedTracks)
                put("importedCount", report.importedCount)
                put("mediumCount", report.mediumCount)
                put("unmatchedCount", report.unmatchedCount)
                if (report.errorMessage != null) put("errorMessage", report.errorMessage)
                put("playlists", JSONArray().apply {
                    for (pl in report.playlists) {
                        put(
                            JSONObject().apply {
                                put("playlistName", pl.playlistName)
                                put("sourceProvider", pl.sourceProvider.name)
                                put("totalSourceTracks", pl.totalSourceTracks)
                                put("importedCount", pl.importedCount)
                                put("mediumCount", pl.mediumCount)
                                put("unmatchedCount", pl.unmatchedCount)
                                if (pl.partialWarning != null) put("partialWarning", pl.partialWarning.name)
                            }
                        )
                    }
                })
                put("entries", JSONArray().apply {
                    for (e in report.entries) {
                        // Persist only actionable (MEDIUM / UNMATCHED) entries to keep report files tiny.
                        if (e.confidence == MatchConfidence.HIGH) continue
                        put(
                            JSONObject().apply {
                                put("id", e.id)
                                put("playlistName", e.playlistName)
                                put("sourceTitle", e.sourceTitle)
                                put("sourceArtist", e.sourceArtist)
                                if (e.sourceAlbum != null) put("sourceAlbum", e.sourceAlbum)
                                if (e.sourceDurationMs != null) put("sourceDurationMs", e.sourceDurationMs)
                                put("confidence", e.confidence.name)
                                if (e.matchedTrack != null) put("matchedTrack", serializeOnlineTrack(e.matchedTrack))
                                put("alternatives", JSONArray().apply {
                                    e.alternatives.forEach { put(serializeOnlineTrack(it)) }
                                })
                                if (e.reason != null) put("reason", e.reason)
                                put("resolvedByUser", e.resolvedByUser)
                            }
                        )
                    }
                })
            }.toString()
        }

        internal fun deserializeReport(raw: String): MigrationReport {
            val obj = JSONObject(raw)
            val playlistsArr = obj.optJSONArray("playlists") ?: JSONArray()
            val playlists = mutableListOf<MigrationPlaylistReport>()
            for (i in 0 until playlistsArr.length()) {
                val p = playlistsArr.optJSONObject(i) ?: continue
                playlists.add(
                    MigrationPlaylistReport(
                        playlistName = p.optString("playlistName"),
                        sourceProvider = runCatching { MigrationProvider.valueOf(p.optString("sourceProvider")) }
                            .getOrDefault(MigrationProvider.CSV_TEXT),
                        totalSourceTracks = p.optInt("totalSourceTracks"),
                        importedCount = p.optInt("importedCount"),
                        mediumCount = p.optInt("mediumCount"),
                        unmatchedCount = p.optInt("unmatchedCount"),
                        partialWarning = p.optString("partialWarning").takeIf { it.isNotBlank() }?.let { n ->
                            runCatching { PartialExtractionReason.valueOf(n) }.getOrNull()
                        },
                    )
                )
            }
            val entriesArr = obj.optJSONArray("entries") ?: JSONArray()
            val entries = mutableListOf<MigrationTrackReportEntry>()
            for (i in 0 until entriesArr.length()) {
                val e = entriesArr.optJSONObject(i) ?: continue
                val altsArr = e.optJSONArray("alternatives") ?: JSONArray()
                val alts = mutableListOf<OnlineTrack>()
                for (j in 0 until altsArr.length()) {
                    altsArr.optJSONObject(j)?.let { alts.add(deserializeOnlineTrack(it)) }
                }
                entries.add(
                    MigrationTrackReportEntry(
                        id = e.optString("id"),
                        playlistName = e.optString("playlistName"),
                        sourceTitle = e.optString("sourceTitle"),
                        sourceArtist = e.optString("sourceArtist"),
                        sourceAlbum = e.optString("sourceAlbum").takeIf { it.isNotBlank() && it != "null" },
                        sourceDurationMs = if (e.has("sourceDurationMs")) e.optLong("sourceDurationMs") else null,
                        confidence = runCatching { MatchConfidence.valueOf(e.optString("confidence")) }
                            .getOrDefault(MatchConfidence.UNMATCHED),
                        matchedTrack = e.optJSONObject("matchedTrack")?.let(::deserializeOnlineTrack),
                        alternatives = alts,
                        reason = e.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                        resolvedByUser = e.optBoolean("resolvedByUser", false),
                    )
                )
            }
            return MigrationReport(
                jobId = obj.optString("jobId"),
                status = runCatching { MigrationJobStatus.valueOf(obj.optString("status")) }
                    .getOrDefault(MigrationJobStatus.COMPLETED),
                createdAtMs = obj.optLong("createdAtMs"),
                updatedAtMs = obj.optLong("updatedAtMs"),
                currentPlaylistName = obj.optString("currentPlaylistName").takeIf { it.isNotBlank() && it != "null" },
                sourceProvider = optStringOrNull(obj, "sourceProvider")?.let { name ->
                    runCatching { MigrationProvider.valueOf(name) }.getOrNull()
                },
                payloadPath = optStringOrNull(obj, "payloadPath"),
                totalTracks = obj.optInt("totalTracks"),
                resolvedTracks = obj.optInt("resolvedTracks"),
                importedCount = obj.optInt("importedCount"),
                mediumCount = obj.optInt("mediumCount"),
                unmatchedCount = obj.optInt("unmatchedCount"),
                playlists = playlists,
                entries = entries,
                errorMessage = obj.optString("errorMessage").takeIf { it.isNotBlank() && it != "null" },
            )
        }

        private fun optStringOrNull(obj: JSONObject, key: String): String? =
            obj.optString(key).takeIf { it.isNotBlank() && it != "null" }

        private fun serializeOnlineTrack(t: OnlineTrack): JSONObject =
            JSONObject().apply {
                put("id", t.id)
                put("title", t.title)
                put("artist", t.artist)
                if (t.album != null) put("album", t.album)
                put("durationMs", t.durationMs)
                if (t.artworkUrl != null) put("artworkUrl", t.artworkUrl)
                put("isStudioTrack", t.isStudioTrack)
                if (t.albumId != null) put("albumId", t.albumId)
                if (t.artistId != null) put("artistId", t.artistId)
                put("isExplicit", t.isExplicit)
            }

        private fun deserializeOnlineTrack(o: JSONObject): OnlineTrack =
            OnlineTrack(
                id = o.optString("id"),
                title = o.optString("title"),
                artist = o.optString("artist"),
                album = o.optString("album").takeIf { it.isNotBlank() && it != "null" },
                durationMs = o.optLong("durationMs"),
                artworkUrl = o.optString("artworkUrl").takeIf { it.isNotBlank() && it != "null" },
                isStudioTrack = o.optBoolean("isStudioTrack", true),
                albumId = o.optString("albumId").takeIf { it.isNotBlank() && it != "null" },
                artistId = o.optString("artistId").takeIf { it.isNotBlank() && it != "null" },
                isExplicit = o.optBoolean("isExplicit", false),
            )
    }
}
