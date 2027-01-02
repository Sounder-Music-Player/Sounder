package org.nov0caina.sounder.online.migration.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BackportBottomSheetBehavior
import com.google.android.material.bottomsheet.BackportBottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nov0caina.sounder.R
import org.nov0caina.sounder.databinding.DialogExternalMigrationBinding
import org.nov0caina.sounder.music.MusicRepository
import org.nov0caina.sounder.online.migration.AppleMusicSourceExtractor
import org.nov0caina.sounder.online.migration.CsvAndTextSourceExtractor
import org.nov0caina.sounder.online.migration.DeezerSourceExtractor
import org.nov0caina.sounder.online.migration.ExternalLinkRouter
import org.nov0caina.sounder.online.migration.ImportedPlaylistPayload
import org.nov0caina.sounder.online.migration.MigrationJobStatus
import org.nov0caina.sounder.online.migration.MigrationProvider
import org.nov0caina.sounder.online.migration.MigrationReport
import org.nov0caina.sounder.online.migration.MigrationReportStore
import org.nov0caina.sounder.online.migration.PartialExtractionReason
import org.nov0caina.sounder.online.migration.PlaylistConflictResolution
import org.nov0caina.sounder.online.migration.PlaylistMigrationWorker
import org.nov0caina.sounder.online.migration.SpotifySourceExtractor
import org.nov0caina.sounder.online.migration.TargetType
import org.nov0caina.sounder.online.migration.UnsupportedProfileException
import org.nov0caina.sounder.online.migration.YouTubeMusicSourceExtractor
import org.nov0caina.sounder.ui.MotionPhysics
import org.nov0caina.sounder.ui.ViewBindingBottomSheetDialogFragment
import org.nov0caina.sounder.ui.attachSpringTouchFeedback
import org.nov0caina.sounder.util.collectImmediately
import org.nov0caina.sounder.util.showToast
import timber.log.Timber as L

/**
 * Primary bottom sheet for migrating external playlists, supported user profiles, and CSV/text
 * track lists into Sounder online-only playlists.
 */
@AndroidEntryPoint
class ExternalMigrationDialogFragment :
    ViewBindingBottomSheetDialogFragment<DialogExternalMigrationBinding>() {

    @Inject lateinit var linkRouter: ExternalLinkRouter
    @Inject lateinit var youtubeExtractor: YouTubeMusicSourceExtractor
    @Inject lateinit var deezerExtractor: DeezerSourceExtractor
    @Inject lateinit var appleMusicExtractor: AppleMusicSourceExtractor
    @Inject lateinit var spotifyExtractor: SpotifySourceExtractor
    @Inject lateinit var csvAndTextExtractor: CsvAndTextSourceExtractor
    @Inject lateinit var reportStore: MigrationReportStore
    @Inject lateinit var musicRepository: MusicRepository

    private var csvFileLauncher: ActivityResultLauncher<Array<String>>? = null
    private var targetPlaylistName: String? = null
    private var isSubmitting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetPlaylistName = arguments?.getString(ARG_TARGET_PLAYLIST)?.takeIf { it.isNotBlank() }
        csvFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importFromDocumentUri(uri)
            }
        }
    }

    override fun onCreateBinding(inflater: LayoutInflater): DialogExternalMigrationBinding =
        DialogExternalMigrationBinding.inflate(inflater)

    override fun onBindingCreated(binding: DialogExternalMigrationBinding, savedInstanceState: Bundle?) {
        super.onBindingCreated(binding, savedInstanceState)

        val initialBottomPadding = binding.migrationSheetContent.paddingBottom
        binding.migrationSheetContent.setOnApplyWindowInsetsListener { view, insets ->
            val compat = WindowInsetsCompat.toWindowInsetsCompat(insets, view)
            val bottom = compat.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()).bottom
            view.updatePadding(bottom = initialBottomPadding + bottom)
            insets
        }

        binding.migrationFetchBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.migrationChooseCsvBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.migrationImportTextBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.migrationLastReportCard.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)

        fun applyMode(isCsvMode: Boolean) {
            binding.migrationLinkContainer.isVisible = !isCsvMode
            binding.migrationCsvContainer.isVisible = isCsvMode
            hideNotice(binding)
        }

        binding.migrationModeGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            applyMode(isCsvMode = checkedIds.contains(R.id.migration_chip_csv))
        }

        binding.migrationUrlInputLayout.setEndIconOnClickListener {
            val current = binding.migrationUrlInput.text?.toString().orEmpty()
            if (current.isBlank()) {
                val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(requireContext())?.toString()
                if (!clipText.isNullOrBlank()) {
                    binding.migrationUrlInput.setText(clipText.trim())
                    binding.migrationUrlInput.setSelection(binding.migrationUrlInput.text?.length ?: 0)
                }
            } else {
                binding.migrationUrlInput.setText("")
            }
        }

        binding.migrationUrlInput.doAfterTextChanged { editable ->
            val text = editable?.toString().orEmpty()
            updateEndIconAndProviderHighlight(binding, text)
        }

        binding.migrationFetchBtn.setOnClickListener {
            val raw = binding.migrationUrlInput.text?.toString().orEmpty()
            handleLinkSubmission(binding, raw)
        }

        binding.migrationChooseCsvBtn.setOnClickListener {
            csvFileLauncher?.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream", "*/*"))
        }

        binding.migrationImportTextBtn.setOnClickListener {
            val rawText = binding.migrationTextInput.text?.toString().orEmpty()
            val name = binding.migrationPlaylistNameInput.text?.toString()?.trim().orEmpty()
            handleRawTextImport(binding, rawText, name.ifBlank { "Imported Playlist" })
        }

        collectImmediately(reportStore.latestReport) { report ->
            bindLastReportCard(binding, report)
        }
        binding.migrationLastReportCard.setOnClickListener {
            val fm = parentFragmentManager
            dismiss()
            MigrationReportDialogFragment.show(fm)
        }

        // Pre-fill from Share Target (`ACTION_SEND`) if provided.
        val prefill = arguments?.getString(ARG_PREFILL_TEXT)?.takeIf { it.isNotBlank() }
        if (prefill != null && savedInstanceState == null) {
            val extractedUrl = ExternalLinkRouter.extractFirstUrl(prefill)
            if (extractedUrl != null) {
                binding.migrationUrlInput.setText(extractedUrl)
            } else {
                binding.migrationModeGroup.check(R.id.migration_chip_csv)
                binding.migrationTextInput.setText(prefill)
            }
        }

        if (arguments?.getBoolean(ARG_OPEN_CSV_TAB, false) == true && savedInstanceState == null) {
            binding.migrationModeGroup.check(R.id.migration_chip_csv)
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BackportBottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BackportBottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun handleLinkSubmission(binding: DialogExternalMigrationBinding, rawInput: String) {
        if (isSubmitting) return
        if (rawInput.isBlank()) {
            showNotice(binding, getString(R.string.msg_migration_invalid_link))
            return
        }
        isSubmitting = true
        setBusy(binding, true)
        hideNotice(binding)

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) { linkRouter.resolve(rawInput) }
                when (resolved.targetType) {
                    TargetType.INVALID -> {
                        showNotice(binding, getString(R.string.msg_migration_invalid_link))
                    }
                    TargetType.UNSUPPORTED_PROVIDER -> {
                        val label = resolved.providerLabel ?: "This service"
                        showNotice(binding, getString(R.string.msg_migration_unsupported_provider, label))
                    }
                    TargetType.UNSUPPORTED_PROFILE -> {
                        showNotice(binding, getString(R.string.msg_migration_apple_profile_unsupported))
                    }
                    TargetType.PRIVATE_PLAYLIST -> {
                        showNotice(binding, getString(R.string.msg_migration_private_playlist))
                    }
                    TargetType.DYNAMIC_MIX -> {
                        showNotice(binding, getString(R.string.msg_migration_dynamic_mix))
                    }
                    TargetType.USER_PROFILE -> {
                        val previews = withContext(Dispatchers.IO) {
                            when (resolved.provider) {
                                MigrationProvider.YOUTUBE_MUSIC -> youtubeExtractor.extractProfilePlaylists(resolved)
                                MigrationProvider.DEEZER -> deezerExtractor.extractProfilePlaylists(resolved)
                                MigrationProvider.SPOTIFY -> spotifyExtractor.extractProfilePlaylists(resolved)
                                MigrationProvider.APPLE_MUSIC -> appleMusicExtractor.extractProfilePlaylists(resolved)
                                else -> emptyList()
                            }
                        }
                        if (previews.isEmpty()) {
                            showNotice(binding, getString(R.string.msg_migration_no_tracks_found))
                        } else {
                            ExternalMigrationBridge.stageProfilePreviews(previews, targetPlaylistName)
                            val fm = parentFragmentManager
                            dismiss()
                            ProfilePlaylistPickerDialogFragment.show(fm)
                        }
                    }
                    TargetType.PLAYLIST -> {
                        val payload = withContext(Dispatchers.IO) {
                            when (resolved.provider) {
                                MigrationProvider.YOUTUBE_MUSIC -> youtubeExtractor.extractPlaylist(resolved)
                                MigrationProvider.DEEZER -> deezerExtractor.extractPlaylist(resolved)
                                MigrationProvider.APPLE_MUSIC -> appleMusicExtractor.extractPlaylist(resolved)
                                MigrationProvider.SPOTIFY -> spotifyExtractor.extractPlaylist(resolved)
                                else -> null
                            }
                        }
                        if (payload == null || payload.tracks.isEmpty()) {
                            showNotice(binding, getString(R.string.msg_migration_no_tracks_found))
                            return@launch
                        }
                        val warningMsg = when (payload.partialWarning) {
                            PartialExtractionReason.SPOTIFY_EMBED_CAP_100,
                            PartialExtractionReason.SPOTIFY_LOGIN_OR_CHALLENGE ->
                                getString(R.string.msg_migration_spotify_cap_hint, payload.tracks.size)
                            PartialExtractionReason.APPLE_JWT_UNAVAILABLE ->
                                getString(R.string.msg_migration_apple_partial_hint)
                            PartialExtractionReason.TRACK_LIMIT_5000 ->
                                getString(R.string.msg_migration_track_limit_hint, payload.tracks.size)
                            else -> null
                        }
                        if (warningMsg != null) {
                            context?.showToast(warningMsg)
                        }
                        val finalPayload = payload.copy(targetPlaylistName = targetPlaylistName)
                        confirmConflictAndEnqueue(finalPayload)
                    }
                }
            } catch (_: UnsupportedProfileException) {
                showNotice(binding, getString(R.string.msg_migration_apple_profile_unsupported))
            } catch (e: Exception) {
                L.w(e, "External playlist extraction failed")
                showNotice(binding, e.message?.takeIf { it.isNotBlank() } ?: getString(R.string.msg_migration_no_tracks_found))
            } finally {
                isSubmitting = false
                if (this@ExternalMigrationDialogFragment.binding != null) {
                    setBusy(requireBinding(), false)
                }
            }
        }
    }

    private fun importFromDocumentUri(uri: Uri) {
        val activeBinding = binding ?: return
        setBusy(activeBinding, true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (fileName, content, tooLarge) = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri)
                        ?.substringBeforeLast('.')
                        ?.takeIf { it.isNotBlank() }
                        ?: "Imported Playlist"
                    val bytes = requireContext().contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_CSV_BYTES) {
                                return@withContext Triple(name, "", true)
                            }
                            out.write(buf, 0, read)
                        }
                        out.toByteArray()
                    } ?: ByteArray(0)
                    Triple(name, String(bytes, Charsets.UTF_8), false)
                }
                if (tooLarge) {
                    showNotice(activeBinding, getString(R.string.msg_migration_file_too_large))
                    return@launch
                }
                val userEnteredName = activeBinding.migrationPlaylistNameInput.text?.toString()?.trim().orEmpty()
                handleRawTextImport(activeBinding, content, userEnteredName.ifBlank { fileName })
            } catch (e: Exception) {
                L.w(e, "Failed to read CSV/TXT document")
                showNotice(activeBinding, getString(R.string.msg_migration_no_tracks_found))
            } finally {
                if (this@ExternalMigrationDialogFragment.binding != null) {
                    setBusy(requireBinding(), false)
                }
            }
        }
    }

    private fun handleRawTextImport(
        binding: DialogExternalMigrationBinding,
        rawText: String,
        playlistName: String,
    ) {
        if (isSubmitting) return
        isSubmitting = true
        setBusy(binding, true)
        hideNotice(binding)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val payload = withContext(Dispatchers.IO) {
                    csvAndTextExtractor.parse(rawText, playlistName)
                        .copy(targetPlaylistName = targetPlaylistName)
                }
                if (payload.tracks.isEmpty()) {
                    showNotice(binding, getString(R.string.msg_migration_no_tracks_found))
                    return@launch
                }
                if (payload.partialWarning == PartialExtractionReason.TRACK_LIMIT_5000) {
                    context?.showToast(getString(R.string.msg_migration_track_limit_hint, payload.tracks.size))
                }
                confirmConflictAndEnqueue(payload)
            } catch (e: Exception) {
                L.w(e, "Failed to parse CSV/text playlist")
                showNotice(binding, getString(R.string.msg_migration_no_tracks_found))
            } finally {
                isSubmitting = false
                if (this@ExternalMigrationDialogFragment.binding != null) {
                    setBusy(requireBinding(), false)
                }
            }
        }
    }

    private suspend fun confirmConflictAndEnqueue(payload: ImportedPlaylistPayload) {
        if (payload.targetPlaylistName != null) {
            enqueueAndOpenReport(payload.copy(conflictResolution = PlaylistConflictResolution.MERGE_NEW_ONLY))
            return
        }
        val existingNames = musicRepository.library?.playlists?.map { it.name.raw }.orEmpty()
        val conflictName = withContext(Dispatchers.IO) {
            reportStore.resolveExistingConflict(payload.sourceKey, payload.title, existingNames)
        }
        if (conflictName == null) {
            enqueueAndOpenReport(payload.copy(conflictResolution = PlaylistConflictResolution.CREATE_NEW))
            return
        }
        if (!isAdded) return
        val options = arrayOf(
            getString(R.string.btn_migration_merge_new),
            getString(R.string.btn_migration_replace_existing),
            getString(R.string.btn_migration_create_copy),
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_migration_duplicate_title)
            .setMessage(getString(R.string.dialog_migration_duplicate_message, conflictName))
            .setItems(options) { _, which ->
                val resolvedPayload = when (which) {
                    0 -> payload.copy(
                        targetPlaylistName = conflictName,
                        conflictResolution = PlaylistConflictResolution.MERGE_NEW_ONLY,
                    )
                    1 -> payload.copy(
                        targetPlaylistName = conflictName,
                        conflictResolution = PlaylistConflictResolution.REPLACE_EXISTING,
                    )
                    else -> payload.copy(
                        targetPlaylistName = null,
                        conflictResolution = PlaylistConflictResolution.CREATE_NEW,
                    )
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    enqueueAndOpenReport(resolvedPayload)
                }
            }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    private suspend fun enqueueAndOpenReport(payload: ImportedPlaylistPayload) {
        val ctx = context?.applicationContext ?: return
        val (jobId, wasQueued) = withContext(Dispatchers.IO) {
            val active = PlaylistMigrationWorker.isMigrationActive(ctx)
            val id = PlaylistMigrationWorker.enqueue(
                context = ctx,
                reportStore = reportStore,
                payloads = listOf(payload),
            )
            id to active
        }
        if (wasQueued) {
            context?.showToast(R.string.msg_migration_queued)
        }
        if (!isAdded) return
        val fm = parentFragmentManager
        dismiss()
        MigrationReportDialogFragment.show(fm, jobId)
    }

    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            requireContext().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()

    private fun setBusy(binding: DialogExternalMigrationBinding, busy: Boolean) {
        binding.migrationProgress.isVisible = busy
        binding.migrationFetchBtn.isEnabled = !busy
        binding.migrationChooseCsvBtn.isEnabled = !busy
        binding.migrationImportTextBtn.isEnabled = !busy
        if (busy) {
            showNotice(binding, getString(R.string.msg_migration_extracting))
        }
    }

    private fun showNotice(binding: DialogExternalMigrationBinding, message: String) {
        binding.migrationNoticeText.text = message
        binding.migrationNoticeCard.isVisible = true
    }

    private fun updateEndIconAndProviderHighlight(
        binding: DialogExternalMigrationBinding,
        rawText: String,
    ) {
        val ctx = context ?: return
        val hasText = rawText.isNotBlank()
        binding.migrationUrlInputLayout.endIconDrawable =
            ContextCompat.getDrawable(ctx, if (hasText) R.drawable.ic_close_24 else R.drawable.ic_copy_24)
        binding.migrationUrlInputLayout.endIconContentDescription =
            getString(if (hasText) R.string.desc_clear_search else R.string.btn_paste_link)

        val cells = listOf(
            MigrationProvider.YOUTUBE_MUSIC to binding.migrationProviderYtm,
            MigrationProvider.DEEZER to binding.migrationProviderDeezer,
            MigrationProvider.APPLE_MUSIC to binding.migrationProviderApple,
            MigrationProvider.SPOTIFY to binding.migrationProviderSpotify,
        )
        val extracted = ExternalLinkRouter.extractFirstUrl(rawText)
        if (extracted == null) {
            cells.forEach { (_, view) -> view.alpha = 1.0f }
            if (!isSubmitting) hideNotice(binding)
            return
        }
        val classified = linkRouter.classify(extracted)
        val matched = classified.provider.takeIf {
            it == MigrationProvider.YOUTUBE_MUSIC ||
                it == MigrationProvider.DEEZER ||
                it == MigrationProvider.APPLE_MUSIC ||
                it == MigrationProvider.SPOTIFY
        }
        if (matched != null) {
            cells.forEach { (provider, view) ->
                view.alpha = if (provider == matched) 1.0f else 0.42f
            }
        } else {
            cells.forEach { (_, view) -> view.alpha = 0.55f }
        }
        if (!isSubmitting) {
            when (classified.targetType) {
                TargetType.PRIVATE_PLAYLIST ->
                    showNotice(binding, getString(R.string.msg_migration_private_playlist))
                TargetType.DYNAMIC_MIX ->
                    showNotice(binding, getString(R.string.msg_migration_dynamic_mix))
                TargetType.UNSUPPORTED_PROFILE ->
                    showNotice(binding, getString(R.string.msg_migration_apple_profile_unsupported))
                TargetType.UNSUPPORTED_PROVIDER ->
                    showNotice(binding, getString(R.string.msg_migration_unsupported_provider, classified.providerLabel ?: "This service"))
                else -> hideNotice(binding)
            }
        }
    }

    private fun bindLastReportCard(
        binding: DialogExternalMigrationBinding,
        report: MigrationReport?,
    ) {
        binding.migrationLastReportCard.isVisible = report != null
        if (report == null) return
        val title = report.playlists.firstOrNull()?.playlistName
            ?: report.currentPlaylistName
            ?: getString(R.string.btn_view_last_report)
        binding.migrationLastReportTitle.text = title
        binding.migrationLastReportSubtitle.text =
            if (report.status == MigrationJobStatus.RUNNING) {
                getString(R.string.notif_migration_progress, report.resolvedTracks, report.totalTracks)
            } else {
                getString(R.string.notif_migration_done_summary, report.importedCount, report.unmatchedCount)
            }
    }

    private fun hideNotice(binding: DialogExternalMigrationBinding) {
        binding.migrationNoticeCard.isVisible = false
    }

    companion object {
        const val TAG = "external_migration_dialog"
        private const val ARG_PREFILL_TEXT = "prefill_text"
        private const val ARG_TARGET_PLAYLIST = "target_playlist"
        private const val ARG_OPEN_CSV_TAB = "open_csv_tab"
        private const val MAX_CSV_BYTES = 5 * 1024 * 1024

        fun newInstance(
            prefillText: String? = null,
            targetPlaylistName: String? = null,
            openCsvTab: Boolean = false,
        ): ExternalMigrationDialogFragment =
            ExternalMigrationDialogFragment().apply {
                arguments = Bundle().apply {
                    if (!prefillText.isNullOrBlank()) putString(ARG_PREFILL_TEXT, prefillText)
                    if (!targetPlaylistName.isNullOrBlank()) putString(ARG_TARGET_PLAYLIST, targetPlaylistName)
                    putBoolean(ARG_OPEN_CSV_TAB, openCsvTab)
                }
            }
    }
}
