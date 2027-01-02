package org.nov0caina.sounder.online.migration.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import com.google.android.material.bottomsheet.BackportBottomSheetBehavior
import com.google.android.material.bottomsheet.BackportBottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nov0caina.sounder.R
import org.nov0caina.sounder.databinding.DialogProfilePlaylistPickerBinding
import org.nov0caina.sounder.databinding.ItemProfilePlaylistChoiceBinding
import org.nov0caina.sounder.music.MusicRepository
import org.nov0caina.sounder.online.migration.DeezerSourceExtractor
import org.nov0caina.sounder.online.migration.ExternalLinkRouter
import org.nov0caina.sounder.online.migration.ImportedPlaylistPayload
import org.nov0caina.sounder.online.migration.ImportedPlaylistPreview
import org.nov0caina.sounder.online.migration.MigrationProvider
import org.nov0caina.sounder.online.migration.MigrationReportStore
import org.nov0caina.sounder.online.migration.PlaylistConflictResolution
import org.nov0caina.sounder.online.migration.PlaylistMigrationWorker
import org.nov0caina.sounder.online.migration.SpotifySourceExtractor
import org.nov0caina.sounder.online.migration.YouTubeMusicSourceExtractor
import org.nov0caina.sounder.ui.MotionPhysics
import org.nov0caina.sounder.ui.ViewBindingBottomSheetDialogFragment
import org.nov0caina.sounder.ui.attachSpringTouchFeedback
import org.nov0caina.sounder.util.showToast
import org.nov0caina.sounder.util.systemBarInsetsCompat
import timber.log.Timber as L

/**
 * Multi-select playlist picker displayed when a user migrates a public YouTube, Deezer, or
 * Spotify user profile URL.
 */
@AndroidEntryPoint
class ProfilePlaylistPickerDialogFragment :
    ViewBindingBottomSheetDialogFragment<DialogProfilePlaylistPickerBinding>() {

    @Inject lateinit var linkRouter: ExternalLinkRouter
    @Inject lateinit var youtubeExtractor: YouTubeMusicSourceExtractor
    @Inject lateinit var deezerExtractor: DeezerSourceExtractor
    @Inject lateinit var spotifyExtractor: SpotifySourceExtractor
    @Inject lateinit var reportStore: MigrationReportStore
    @Inject lateinit var musicRepository: MusicRepository

    private val selectedIds = linkedSetOf<String>()
    private var previews: List<ImportedPlaylistPreview> = emptyList()
    private var targetPlaylistName: String? = null

    override fun onCreateBinding(inflater: LayoutInflater): DialogProfilePlaylistPickerBinding =
        DialogProfilePlaylistPickerBinding.inflate(inflater)

    override fun onBindingCreated(binding: DialogProfilePlaylistPickerBinding, savedInstanceState: Bundle?) {
        super.onBindingCreated(binding, savedInstanceState)
        binding.pickerSheetContent.setOnApplyWindowInsetsListener { view, insets ->
            view.updatePadding(bottom = insets.systemBarInsetsCompat.bottom)
            insets
        }
        val displayHeight = resources.displayMetrics.heightPixels
        val maxRecyclerHeight = (displayHeight * 0.56f).toInt().coerceAtLeast(240)
        binding.pickerRecycler.addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
            val height = bottom - top
            if (height > maxRecyclerHeight) {
                val lp = view.layoutParams
                if (lp.height != maxRecyclerHeight) {
                    lp.height = maxRecyclerHeight
                    view.layoutParams = lp
                }
            }
        }
        binding.pickerImportBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        previews = ExternalMigrationBridge.getProfilePreviews()
        targetPlaylistName = ExternalMigrationBridge.getPendingTargetPlaylistName()
        if (previews.isEmpty()) {
            dismiss()
            return
        }
        selectedIds.clear()
        selectedIds.addAll(previews.map { it.sourceId })

        val adapter = PreviewAdapter(
            items = previews,
            isSelected = { it.sourceId in selectedIds },
            onToggle = { preview ->
                if (!selectedIds.add(preview.sourceId)) selectedIds.remove(preview.sourceId)
                updateImportButton(binding)
            },
        )
        binding.pickerRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.pickerRecycler.adapter = adapter

        binding.pickerSelectAllBtn.setOnClickListener {
            selectedIds.addAll(previews.map { it.sourceId })
            adapter.notifyItemRangeChanged(0, previews.size)
            updateImportButton(binding)
        }
        binding.pickerClearAllBtn.setOnClickListener {
            selectedIds.clear()
            adapter.notifyItemRangeChanged(0, previews.size)
            updateImportButton(binding)
        }
        binding.pickerImportBtn.setOnClickListener {
            val chosen = previews.filter { it.sourceId in selectedIds }
            if (chosen.isNotEmpty()) {
                extractAndEnqueue(binding, chosen)
            }
        }
        updateImportButton(binding)
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BackportBottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BackportBottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun updateImportButton(binding: DialogProfilePlaylistPickerBinding) {
        val count = selectedIds.size
        binding.pickerImportBtn.isEnabled = count > 0
        binding.pickerImportBtn.text = getString(R.string.fmt_import_selected_count, count)
    }

    private fun extractAndEnqueue(
        binding: DialogProfilePlaylistPickerBinding,
        chosen: List<ImportedPlaylistPreview>,
    ) {
        binding.pickerProgress.isVisible = true
        binding.pickerImportBtn.isEnabled = false
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val payloads = withContext(Dispatchers.IO) {
                val collected = mutableListOf<ImportedPlaylistPayload>()
                for (preview in chosen) {
                    try {
                        val link = linkRouter.classify(preview.sourceUrl)
                        val payload = when (preview.provider) {
                            MigrationProvider.YOUTUBE_MUSIC -> youtubeExtractor.extractPlaylist(link)
                            MigrationProvider.DEEZER -> deezerExtractor.extractPlaylist(link)
                            MigrationProvider.SPOTIFY -> spotifyExtractor.extractPlaylist(link)
                            else -> null
                        }
                        if (payload != null && payload.tracks.isNotEmpty()) {
                            collected.add(payload.copy(targetPlaylistName = targetPlaylistName))
                        }
                    } catch (e: Exception) {
                        L.w(e, "Failed to extract profile playlist %s", preview.title)
                    }
                }
                collected
            }
            if (payloads.isEmpty()) {
                context?.showToast(R.string.msg_migration_no_tracks_found)
                if (this@ProfilePlaylistPickerDialogFragment.binding != null) {
                    requireBinding().pickerProgress.isVisible = false
                    updateImportButton(requireBinding())
                }
                return@launch
            }
            ExternalMigrationBridge.clearProfilePreviews()
            if (targetPlaylistName != null) {
                enqueuePayloads(
                    appContext,
                    payloads.map { it.copy(conflictResolution = PlaylistConflictResolution.MERGE_NEW_ONLY) },
                )
                return@launch
            }
            val existingNames = musicRepository.library?.playlists?.map { it.name.raw }.orEmpty()
            val conflicts = withContext(Dispatchers.IO) {
                payloads.associateWith { p ->
                    reportStore.resolveExistingConflict(p.sourceKey, p.title, existingNames)
                }.filterValues { it != null }
            }
            if (conflicts.isEmpty()) {
                enqueuePayloads(appContext, payloads)
                return@launch
            }
            if (!isAdded) return@launch
            val message = if (conflicts.size == 1) {
                getString(R.string.dialog_migration_duplicate_message, conflicts.values.first())
            } else {
                getString(R.string.dialog_migration_duplicate_multi_message, conflicts.size)
            }
            val options = arrayOf(
                getString(R.string.btn_migration_merge_new),
                getString(R.string.btn_migration_replace_existing),
                getString(R.string.btn_migration_create_copy),
            )
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.dialog_migration_duplicate_title)
                .setMessage(message)
                .setItems(options) { _, which ->
                    val mode = when (which) {
                        0 -> PlaylistConflictResolution.MERGE_NEW_ONLY
                        1 -> PlaylistConflictResolution.REPLACE_EXISTING
                        else -> PlaylistConflictResolution.CREATE_NEW
                    }
                    val resolved = payloads.map { p ->
                        val matchedExisting = conflicts[p]
                        if (matchedExisting != null && mode != PlaylistConflictResolution.CREATE_NEW) {
                            p.copy(targetPlaylistName = matchedExisting, conflictResolution = mode)
                        } else {
                            p.copy(targetPlaylistName = null, conflictResolution = PlaylistConflictResolution.CREATE_NEW)
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        enqueuePayloads(appContext, resolved)
                    }
                }
                .setNegativeButton(R.string.lbl_cancel) { _, _ ->
                    if (this@ProfilePlaylistPickerDialogFragment.binding != null) {
                        requireBinding().pickerProgress.isVisible = false
                        updateImportButton(requireBinding())
                    }
                }
                .show()
        }
    }

    private suspend fun enqueuePayloads(
        appContext: android.content.Context,
        payloads: List<ImportedPlaylistPayload>,
    ) {
        val wasActive = withContext(Dispatchers.IO) {
            val active = reportStore.reports.value.any { it.status == org.nov0caina.sounder.online.migration.MigrationJobStatus.RUNNING }
            PlaylistMigrationWorker.enqueue(
                context = appContext,
                reportStore = reportStore,
                payloads = payloads,
            )
            active
        }
        if (wasActive || payloads.size > 1) {
            context?.showToast(R.string.msg_migration_queued)
        }
        if (!isAdded) return
        dismiss()
    }

    private class PreviewAdapter(
        private val items: List<ImportedPlaylistPreview>,
        private val isSelected: (ImportedPlaylistPreview) -> Boolean,
        private val onToggle: (ImportedPlaylistPreview) -> Unit,
    ) : RecyclerView.Adapter<PreviewAdapter.VH>() {

        class VH(val binding: ItemProfilePlaylistChoiceBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemProfilePlaylistChoiceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.binding.root.context
            holder.binding.choiceTitle.text = item.title
            val providerName = PlaylistMigrationsFragment.localizedProviderName(ctx, item.provider)
            holder.binding.choiceSubtitle.text =
                if (item.trackCount != null && item.trackCount > 0) {
                    ctx.getString(
                        R.string.fmt_provider_with_tracks,
                        providerName,
                        ctx.getString(R.string.fmt_track_count, item.trackCount),
                    )
                } else {
                    providerName
                }
            holder.binding.choiceCheckbox.isChecked = isSelected(item)
            if (!item.coverUrl.isNullOrBlank()) {
                holder.binding.choiceCover.load(item.coverUrl)
            } else {
                holder.binding.choiceCover.setImageResource(R.drawable.ic_playlist_24)
            }
            holder.binding.root.setOnClickListener {
                onToggle(item)
                holder.binding.choiceCheckbox.isChecked = isSelected(item)
            }
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        const val TAG = "profile_playlist_picker_dialog"

        fun show(fragmentManager: FragmentManager) {
            if (fragmentManager.findFragmentByTag(TAG) != null) return
            ProfilePlaylistPickerDialogFragment().show(fragmentManager, TAG)
        }
    }
}
