package org.nov0caina.sounder.online.migration.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.nov0caina.sounder.online.migration.ImportedPlaylistPreview

/**
 * In-process handoff bridge for:
 * - Android Share (`ACTION_SEND`, `text/plain`) payloads arriving in `MainActivity` before
 *   `MainFragment` attaches.
 * - Multi-playlist profile preview lists handed from `ExternalMigrationDialogFragment` to
 *   `ProfilePlaylistPickerDialogFragment` without Bundle size limits.
 */
object ExternalMigrationBridge {
    private val _pendingSharedText = MutableStateFlow<String?>(null)
    val pendingSharedText: StateFlow<String?> = _pendingSharedText.asStateFlow()

    private val _pendingOpenMigrationCenter = MutableStateFlow(false)
    val pendingOpenMigrationCenter: StateFlow<Boolean> = _pendingOpenMigrationCenter.asStateFlow()

    @Volatile
    private var pendingProfilePreviews: List<ImportedPlaylistPreview> = emptyList()

    @Volatile
    private var pendingTargetPlaylistName: String? = null

    fun postSharedText(rawText: String?) {
        val trimmed = rawText?.trim()?.takeIf { it.isNotBlank() } ?: return
        _pendingSharedText.value = trimmed
    }

    fun consumeSharedText(): String? {
        val current = _pendingSharedText.value
        _pendingSharedText.value = null
        return current
    }

    fun postOpenMigrationCenter() {
        _pendingOpenMigrationCenter.value = true
    }

    fun consumeOpenMigrationCenter(): Boolean {
        val current = _pendingOpenMigrationCenter.value
        _pendingOpenMigrationCenter.value = false
        return current
    }

    fun stageProfilePreviews(previews: List<ImportedPlaylistPreview>, targetPlaylistName: String?) {
        pendingProfilePreviews = previews
        pendingTargetPlaylistName = targetPlaylistName
    }

    fun getProfilePreviews(): List<ImportedPlaylistPreview> = pendingProfilePreviews

    fun getPendingTargetPlaylistName(): String? = pendingTargetPlaylistName

    fun clearProfilePreviews() {
        pendingProfilePreviews = emptyList()
        pendingTargetPlaylistName = null
    }
}
