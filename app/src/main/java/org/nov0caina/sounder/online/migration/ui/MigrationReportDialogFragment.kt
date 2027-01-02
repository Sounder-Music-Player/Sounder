package org.nov0caina.sounder.online.migration.ui

import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.work.WorkManager
import coil3.load
import coil3.request.crossfade
import coil3.request.error
import coil3.request.placeholder
import com.google.android.material.bottomsheet.BackportBottomSheetBehavior
import com.google.android.material.bottomsheet.BackportBottomSheetDialog
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nov0caina.sounder.R
import org.nov0caina.sounder.databinding.DialogMigrationReportBinding
import org.nov0caina.sounder.databinding.ItemMigrationImportedTrackBinding
import org.nov0caina.sounder.databinding.ItemMigrationReviewTrackBinding
import org.nov0caina.sounder.music.MusicRepository
import org.nov0caina.sounder.online.innertube.InnerTubeClient
import org.nov0caina.sounder.online.migration.MatchConfidence
import org.nov0caina.sounder.online.migration.MigrationJobStatus
import org.nov0caina.sounder.online.migration.MigrationReport
import org.nov0caina.sounder.online.migration.MigrationReportStore
import org.nov0caina.sounder.online.migration.MigrationTrackReportEntry
import org.nov0caina.sounder.online.migration.PartialExtractionReason
import org.nov0caina.sounder.online.migration.PlaylistMigrationWorker
import org.nov0caina.sounder.online.model.OnlineCover
import org.nov0caina.sounder.online.model.OnlineSong
import org.nov0caina.sounder.online.model.OnlineTrack
import org.nov0caina.sounder.playback.formatDurationMs
import org.nov0caina.sounder.ui.MotionPhysics
import org.nov0caina.sounder.ui.ViewBindingBottomSheetDialogFragment
import org.nov0caina.sounder.ui.attachSpringTouchFeedback
import org.nov0caina.sounder.util.collectImmediately
import org.nov0caina.sounder.util.showToast
import org.nov0caina.sounder.util.systemBarInsetsCompat

/**
 * Displays live progress while [PlaylistMigrationWorker] runs and the persisted post-import
 * review report with 3 interactive KPI tabs (Imported, Review, Not found), zero-lag
 * virtualization for thousands of imported tracks, and a sticky footer.
 */
@AndroidEntryPoint
class MigrationReportDialogFragment :
    ViewBindingBottomSheetDialogFragment<DialogMigrationReportBinding>() {

    @Inject lateinit var reportStore: MigrationReportStore
    @Inject lateinit var musicRepository: MusicRepository
    @Inject lateinit var innerTubeClient: InnerTubeClient

    private enum class ReportTab { IMPORTED, REVIEW, UNMATCHED }

    private sealed interface ReportListItem {
        val stableId: String

        data class ImportedRow(
            override val stableId: String,
            val title: String,
            val artist: String,
            val playlistName: String,
            val artworkUrl: String?,
        ) : ReportListItem

        data class ActionableRow(
            val entry: MigrationTrackReportEntry,
        ) : ReportListItem {
            override val stableId: String = entry.id
        }
    }

    private var activeTab: ReportTab? = null
    private lateinit var adapter: ReportAdapter
    private var currentReport: MigrationReport? = null
    private var loadedRequestedReport: MigrationReport? = null
    private var cachedImportedKey: String? = null
    private var cachedImportedRows: List<ReportListItem.ImportedRow> = emptyList()
    private var importedLoadJob: Job? = null

    override fun onCreateBinding(inflater: LayoutInflater): DialogMigrationReportBinding =
        DialogMigrationReportBinding.inflate(inflater)

    override fun onBindingCreated(binding: DialogMigrationReportBinding, savedInstanceState: Bundle?) {
        super.onBindingCreated(binding, savedInstanceState)

        val initialFooterBottomPadding = binding.reportFooterBar.paddingBottom
        binding.reportFooterBar.setOnApplyWindowInsetsListener { view, insets ->
            view.updatePadding(bottom = initialFooterBottomPadding + insets.systemBarInsetsCompat.bottom)
            insets
        }
        binding.reportCancelBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.reportCloseBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.reportStatImportedCard.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.reportStatReviewCard.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.reportStatUnmatchedCard.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)

        adapter = ReportAdapter(
            onPrimaryAction = { entry ->
                if (entry.confidence == MatchConfidence.MEDIUM) {
                    showSwapDialog(entry)
                } else {
                    showManualAtvSearchDialog(entry)
                }
            },
            onSecondaryAction = { entry ->
                removeEntryFromPlaylist(entry)
            },
        )
        binding.reportRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.reportRecycler.itemAnimator = null
        binding.reportRecycler.adapter = adapter
        capRecyclerHeight(binding)

        binding.reportCancelBtn.setOnClickListener {
            val activeJobId = currentReport?.jobId ?: arguments?.getString(ARG_JOB_ID)
            if (!activeJobId.isNullOrBlank()) {
                reportStore.requestCancelJob(activeJobId)
            } else {
                WorkManager.getInstance(requireContext()).cancelUniqueWork(PlaylistMigrationWorker.WORK_NAME)
            }
            context?.showToast(R.string.msg_migration_cancelled)
        }
        binding.reportCloseBtn.setOnClickListener { dismiss() }

        binding.reportStatImportedCard.setOnClickListener {
            activeTab = ReportTab.IMPORTED
            updateTabSelection(binding)
            currentReport?.let { renderList(binding, it) }
        }
        binding.reportStatReviewCard.setOnClickListener {
            activeTab = ReportTab.REVIEW
            updateTabSelection(binding)
            currentReport?.let { renderList(binding, it) }
        }
        binding.reportStatUnmatchedCard.setOnClickListener {
            activeTab = ReportTab.UNMATCHED
            updateTabSelection(binding)
            currentReport?.let { renderList(binding, it) }
        }

        val requestedJobId = arguments?.getString(ARG_JOB_ID)
        val appContext = requireContext().applicationContext
        // Load requested report & reconcile any zombie RUNNING state strictly off the main thread.
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val candidate = if (!requestedJobId.isNullOrBlank()) {
                reportStore.loadReport(requestedJobId)
            } else {
                reportStore.latestReport.value ?: reportStore.loadLatestFromDisk()
            }
            val reconciled = if (candidate?.status == MigrationJobStatus.RUNNING &&
                !PlaylistMigrationWorker.isMigrationActive(appContext)
            ) {
                reportStore.markInterruptedIfRunning(candidate.jobId) ?: candidate
            } else {
                candidate
            }
            if (reconciled != null) {
                withContext(Dispatchers.Main) {
                    if (this@MigrationReportDialogFragment.binding != null) {
                        loadedRequestedReport = reconciled
                        if (reportStore.latestReport.value?.jobId != reconciled.jobId) {
                            currentReport = reconciled
                            renderReport(requireBinding(), reconciled)
                        }
                    }
                }
            }
        }

        collectImmediately(reportStore.reports) { allReports ->
            val target = if (!requestedJobId.isNullOrBlank()) {
                allReports.firstOrNull { it.jobId == requestedJobId } ?: loadedRequestedReport
            } else {
                reportStore.latestReport.value ?: loadedRequestedReport
            }
            if (target != null) {
                currentReport = target
                renderReport(binding, target)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BackportBottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BackportBottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun capRecyclerHeight(binding: DialogMigrationReportBinding) {
        val displayHeight = resources.displayMetrics.heightPixels
        val maxRecyclerHeight = (displayHeight * 0.50f).toInt().coerceAtLeast(240)
        binding.reportRecycler.addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
            val height = bottom - top
            if (height > maxRecyclerHeight) {
                val lp = view.layoutParams
                if (lp.height != maxRecyclerHeight) {
                    lp.height = maxRecyclerHeight
                    view.layoutParams = lp
                }
            }
        }
    }

    private fun renderReport(binding: DialogMigrationReportBinding, report: MigrationReport) {
        val isRunning = report.status == MigrationJobStatus.RUNNING
        binding.reportProgressContainer.isVisible = isRunning
        binding.reportSummaryContainer.isVisible = !isRunning

        if (isRunning) {
            binding.reportProgressTitle.text = report.currentPlaylistName ?: getString(R.string.notif_migration_title)
            binding.reportProgressBar.isIndeterminate = report.totalTracks <= 0
            if (report.totalTracks > 0) {
                binding.reportProgressBar.max = report.totalTracks
                binding.reportProgressBar.progress = report.resolvedTracks
            }
            binding.reportProgressText.text = getString(
                R.string.notif_migration_progress,
                report.resolvedTracks,
                report.totalTracks,
            )
            return
        }

        val partialReason = report.playlists.firstNotNullOfOrNull { it.partialWarning }
        val warningText = when (partialReason) {
            PartialExtractionReason.SPOTIFY_EMBED_CAP_100,
            PartialExtractionReason.SPOTIFY_LOGIN_OR_CHALLENGE ->
                getString(R.string.msg_migration_spotify_cap_hint, report.totalTracks)
            PartialExtractionReason.APPLE_JWT_UNAVAILABLE ->
                getString(R.string.msg_migration_apple_partial_hint)
            PartialExtractionReason.TRACK_LIMIT_5000 ->
                getString(R.string.msg_migration_track_limit_hint, report.totalTracks)
            else -> null
        }
        binding.reportWarningCard.isVisible = warningText != null
        if (warningText != null) {
            binding.reportWarningText.text = warningText
            binding.reportWarningCard.setOnClickListener {
                dismiss()
            }
        }

        val reviewCount = report.reviewEntries.size
        val unmatchedCount = report.unmatchedEntries.size
        binding.reportStatImportedCount.text = report.importedCount.toString()
        binding.reportStatReviewCount.text = reviewCount.toString()
        binding.reportStatUnmatchedCount.text = unmatchedCount.toString()

        val errorColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorError)
        val primaryTextColor = MaterialColors.getColor(binding.root, android.R.attr.textColorPrimary)
        binding.reportStatUnmatchedCount.setTextColor(if (unmatchedCount > 0) errorColor else primaryTextColor)

        if (activeTab == null) {
            activeTab = when {
                reviewCount > 0 -> ReportTab.REVIEW
                unmatchedCount > 0 -> ReportTab.UNMATCHED
                else -> ReportTab.IMPORTED
            }
        }
        updateTabSelection(binding)
        renderList(binding, report)
    }

    private fun updateTabSelection(binding: DialogMigrationReportBinding) {
        val density = resources.displayMetrics.density
        val activeBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)
        val inactiveBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val activeStroke = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val inactiveStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val activeWidth = (2 * density).toInt().coerceAtLeast(2)
        val inactiveWidth = (1 * density).toInt().coerceAtLeast(1)

        fun styleCard(card: com.google.android.material.card.MaterialCardView, selected: Boolean) {
            card.setCardBackgroundColor(if (selected) activeBg else inactiveBg)
            card.strokeColor = if (selected) activeStroke else inactiveStroke
            card.strokeWidth = if (selected) activeWidth else inactiveWidth
        }

        styleCard(binding.reportStatImportedCard, activeTab == ReportTab.IMPORTED)
        styleCard(binding.reportStatReviewCard, activeTab == ReportTab.REVIEW)
        styleCard(binding.reportStatUnmatchedCard, activeTab == ReportTab.UNMATCHED)
    }

    private fun renderList(binding: DialogMigrationReportBinding, report: MigrationReport) {
        val tab = activeTab ?: ReportTab.IMPORTED
        if (tab == ReportTab.IMPORTED) {
            val cacheKey = "${report.jobId}_${report.updatedAtMs}"
            if (cachedImportedKey == cacheKey) {
                submitItems(binding, cachedImportedRows, scrollTop = true)
                return
            }
            importedLoadJob?.cancel()
            importedLoadJob = viewLifecycleOwner.lifecycleScope.launch {
                val rows = withContext(Dispatchers.Default) {
                    buildImportedRows(report)
                }
                cachedImportedKey = cacheKey
                cachedImportedRows = rows
                if (this@MigrationReportDialogFragment.binding != null && activeTab == ReportTab.IMPORTED) {
                    submitItems(requireBinding(), rows, scrollTop = true)
                }
            }
            return
        }

        importedLoadJob?.cancel()
        val entries = if (tab == ReportTab.UNMATCHED) report.unmatchedEntries else report.reviewEntries
        val items = entries.map { ReportListItem.ActionableRow(it) }
        submitItems(binding, items, scrollTop = true)
    }

    private fun buildImportedRows(report: MigrationReport): List<ReportListItem.ImportedRow> {
        val rows = ArrayList<ReportListItem.ImportedRow>(report.importedCount.coerceAtLeast(0))
        val playlistNames = report.playlists.map { it.playlistName }.ifEmpty {
            listOfNotNull(report.currentPlaylistName)
        }
        for (plName in playlistNames) {
            val songs = musicRepository.getOnlineTracksForPlaylist(plName)
            for (i in songs.indices) {
                val song = songs[i]
                val track = song.onlineTrack
                val artworkUrl = track.artworkUrl?.takeIf { it.isNotBlank() }
                    ?: (song.cover as? OnlineCover)?.artworkUrl
                rows.add(
                    ReportListItem.ImportedRow(
                        stableId = "imp_${plName}_${track.id}_$i",
                        title = track.title,
                        artist = track.artist,
                        playlistName = plName,
                        artworkUrl = artworkUrl,
                    )
                )
            }
        }
        if (rows.isEmpty()) {
            report.entries.forEach { entry ->
                val track = entry.matchedTrack ?: return@forEach
                rows.add(
                    ReportListItem.ImportedRow(
                        stableId = "imp_ent_${entry.id}",
                        title = track.title,
                        artist = track.artist,
                        playlistName = entry.playlistName,
                        artworkUrl = track.artworkUrl,
                    )
                )
            }
        }
        return rows
    }

    private fun submitItems(
        binding: DialogMigrationReportBinding,
        items: List<ReportListItem>,
        scrollTop: Boolean,
    ) {
        binding.reportEmptyContainer.isVisible = items.isEmpty()
        binding.reportRecycler.isVisible = items.isNotEmpty()
        adapter.submitList(items) {
            if (scrollTop && this@MigrationReportDialogFragment.binding != null && items.isNotEmpty()) {
                binding.reportRecycler.scrollToPosition(0)
            }
        }
    }

    private fun showSwapDialog(entry: MigrationTrackReportEntry) {
        val options = entry.alternatives
        if (options.isEmpty()) {
            showManualAtvSearchDialog(entry)
            return
        }
        val candidateAdapter = createCandidateAdapter(options)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(entry.sourceTitle)
            .setAdapter(candidateAdapter) { _, which ->
                val chosen = options[which]
                applyReplacement(entry, chosen)
            }
            .setNeutralButton(R.string.btn_search_atv) { _, _ ->
                showManualAtvSearchDialog(entry)
            }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    private fun createCandidateAdapter(candidates: List<OnlineTrack>): ArrayAdapter<OnlineTrack> {
        val ctx = requireContext()
        return object : ArrayAdapter<OnlineTrack>(ctx, 0, candidates) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val rowView = convertView ?: LayoutInflater.from(ctx)
                    .inflate(R.layout.item_migration_swap_candidate, parent, false)
                val track = candidates[position]
                val cover = rowView.findViewById<ImageView>(R.id.swap_candidate_cover)
                val title = rowView.findViewById<TextView>(R.id.swap_candidate_title)
                val subtitle = rowView.findViewById<TextView>(R.id.swap_candidate_subtitle)
                title.text = track.title
                val dur = if (track.durationMs > 0L) track.durationMs.formatDurationMs(true) else null
                subtitle.text = if (dur != null) "${track.artist} · $dur" else track.artist
                if (!track.artworkUrl.isNullOrBlank()) {
                    cover.load(track.artworkUrl) {
                        crossfade(false)
                        placeholder(R.drawable.ic_song_24)
                        error(R.drawable.ic_song_24)
                    }
                } else {
                    cover.setImageResource(R.drawable.ic_song_24)
                }
                return rowView
            }
        }
    }

    private fun showManualAtvSearchDialog(entry: MigrationTrackReportEntry) {
        val input = EditText(requireContext()).apply {
            setText("${entry.sourceTitle} ${entry.sourceArtist}".trim())
            hint = getString(R.string.hint_search_atv_track)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.btn_search_atv)
            .setView(input)
            .setPositiveButton(R.string.btn_search_atv) { _, _ ->
                val query = input.text?.toString()?.trim().orEmpty()
                if (query.isNotBlank()) {
                    runManualAtvSearch(entry, query)
                }
            }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    private fun runManualAtvSearch(entry: MigrationTrackReportEntry, query: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            // Strictly official audio search (`searchSongsLightweight` enforces MUSIC_VIDEO_TYPE_ATV).
            val results = innerTubeClient.searchSongsLightweight(query).filter { it.isStudioTrack }
            if (results.isEmpty()) {
                context?.showToast(R.string.msg_migration_no_atv_results)
                return@launch
            }
            val top = results.take(8)
            val candidateAdapter = createCandidateAdapter(top)
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(query)
                .setAdapter(candidateAdapter) { _, which ->
                    val chosen = top[which]
                    if (entry.matchedTrack != null) {
                        applyReplacement(entry, chosen)
                    } else {
                        appendUnmatchedTrack(entry, chosen)
                    }
                }
                .setNegativeButton(R.string.lbl_cancel, null)
                .show()
        }
    }

    private fun applyReplacement(entry: MigrationTrackReportEntry, newTrack: OnlineTrack) {
        val report = currentReport ?: return
        val oldId = entry.matchedTrack?.id ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            musicRepository.replaceOnlineTrackInPlaylist(entry.playlistName, oldId, newTrack)
            withContext(Dispatchers.IO) {
                reportStore.markEntryResolved(report.jobId, entry.id, replacementTrack = newTrack)
            }
            context?.showToast(R.string.msg_migration_track_updated)
        }
    }

    private fun appendUnmatchedTrack(entry: MigrationTrackReportEntry, newTrack: OnlineTrack) {
        val report = currentReport ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val song = OnlineSong(newTrack, Uri.parse("https://www.youtube.com/watch?v=${newTrack.id}"))
            val playlist = musicRepository.library?.playlists?.find {
                it.name.raw.equals(entry.playlistName, ignoreCase = true)
            }
            if (playlist != null) {
                musicRepository.addToPlaylist(listOf(song), playlist)
            } else {
                musicRepository.createPlaylist(entry.playlistName, listOf(song))
            }
            withContext(Dispatchers.IO) {
                reportStore.markEntryResolved(report.jobId, entry.id, replacementTrack = newTrack)
            }
            context?.showToast(R.string.msg_migration_track_added)
        }
    }

    private fun removeEntryFromPlaylist(entry: MigrationTrackReportEntry) {
        val report = currentReport ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            entry.matchedTrack?.id?.let { id ->
                musicRepository.removeOnlineTrackFromPlaylist(entry.playlistName, id)
            }
            withContext(Dispatchers.IO) {
                reportStore.markEntryResolved(report.jobId, entry.id, replacementTrack = null, removed = true)
            }
            context?.showToast(R.string.msg_migration_track_removed)
        }
    }

    private class ReportAdapter(
        private val onPrimaryAction: (MigrationTrackReportEntry) -> Unit,
        private val onSecondaryAction: (MigrationTrackReportEntry) -> Unit,
    ) : ListAdapter<ReportListItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

        class ActionableVH(val binding: ItemMigrationReviewTrackBinding) :
            RecyclerView.ViewHolder(binding.root)

        class ImportedVH(val binding: ItemMigrationImportedTrackBinding) :
            RecyclerView.ViewHolder(binding.root)

        override fun getItemViewType(position: Int): Int =
            when (getItem(position)) {
                is ReportListItem.ImportedRow -> VIEW_TYPE_IMPORTED
                is ReportListItem.ActionableRow -> VIEW_TYPE_ACTIONABLE
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                VIEW_TYPE_IMPORTED ->
                    ImportedVH(ItemMigrationImportedTrackBinding.inflate(inflater, parent, false))
                else ->
                    ActionableVH(ItemMigrationReviewTrackBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = getItem(position)) {
                is ReportListItem.ImportedRow -> bindImported(holder as ImportedVH, item)
                is ReportListItem.ActionableRow -> bindActionable(holder as ActionableVH, item.entry)
            }
        }

        private fun bindImported(holder: ImportedVH, item: ReportListItem.ImportedRow) {
            holder.binding.importedTrackTitle.text = item.title
            holder.binding.importedTrackSubtitle.text = "${item.artist} · ${item.playlistName}"
            if (!item.artworkUrl.isNullOrBlank()) {
                holder.binding.importedTrackCover.load(item.artworkUrl) {
                    crossfade(false)
                    placeholder(R.drawable.ic_song_24)
                    error(R.drawable.ic_song_24)
                }
            } else {
                holder.binding.importedTrackCover.setImageResource(R.drawable.ic_song_24)
            }
        }

        private fun bindActionable(holder: ActionableVH, entry: MigrationTrackReportEntry) {
            val ctx = holder.binding.root.context
            holder.binding.reviewSourceTitle.text = entry.sourceTitle
            holder.binding.reviewSourceSubtitle.text = "${entry.sourceArtist} · ${entry.playlistName}"
            if (entry.confidence == MatchConfidence.MEDIUM && entry.matchedTrack != null) {
                val primaryColor = MaterialColors.getColor(holder.binding.root, androidx.appcompat.R.attr.colorPrimary)
                holder.binding.reviewMatchStatus.setTextColor(ColorStateList.valueOf(primaryColor))
                holder.binding.reviewMatchStatus.text = "-> ${entry.matchedTrack.title} - ${entry.matchedTrack.artist}"
                holder.binding.reviewPrimaryBtn.setText(R.string.btn_swap_match)
                holder.binding.reviewPrimaryBtn.setIconResource(R.drawable.ic_refresh_24)
                holder.binding.reviewSecondaryBtn.isVisible = true
            } else {
                val errorColor = MaterialColors.getColor(holder.binding.root, androidx.appcompat.R.attr.colorError)
                holder.binding.reviewMatchStatus.setTextColor(ColorStateList.valueOf(errorColor))
                holder.binding.reviewMatchStatus.text = ctx.getString(R.string.lbl_migration_atv_not_found)
                holder.binding.reviewPrimaryBtn.setText(R.string.btn_search_atv)
                holder.binding.reviewPrimaryBtn.setIconResource(R.drawable.ic_search_24)
                holder.binding.reviewSecondaryBtn.isVisible = false
            }
            holder.binding.reviewPrimaryBtn.setOnClickListener { onPrimaryAction(entry) }
            holder.binding.reviewSecondaryBtn.setOnClickListener { onSecondaryAction(entry) }
        }

        companion object {
            private const val VIEW_TYPE_IMPORTED = 0
            private const val VIEW_TYPE_ACTIONABLE = 1

            private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<ReportListItem>() {
                override fun areItemsTheSame(
                    oldItem: ReportListItem,
                    newItem: ReportListItem,
                ): Boolean = oldItem.stableId == newItem.stableId

                override fun areContentsTheSame(
                    oldItem: ReportListItem,
                    newItem: ReportListItem,
                ): Boolean = oldItem == newItem
            }
        }
    }

    companion object {
        const val TAG = "migration_report_dialog"
        private const val ARG_JOB_ID = "job_id"

        fun show(fragmentManager: FragmentManager, jobId: String? = null) {
            val existing = fragmentManager.findFragmentByTag(TAG)
            if (existing != null) return
            MigrationReportDialogFragment().apply {
                if (!jobId.isNullOrBlank()) {
                    arguments = Bundle().apply { putString(ARG_JOB_ID, jobId) }
                }
            }.show(fragmentManager, TAG)
        }
    }
}
