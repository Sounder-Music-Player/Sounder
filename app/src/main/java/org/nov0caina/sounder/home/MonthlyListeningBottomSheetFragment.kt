package org.nov0caina.sounder.home

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import java.util.Locale
import androidx.core.os.bundleOf
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import coil3.load
import coil3.request.crossfade
import coil3.request.error
import coil3.request.placeholder
import coil3.size.Scale
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nov0caina.sounder.R
import org.nov0caina.sounder.databinding.DialogMonthlyListeningInsightsBinding
import org.nov0caina.sounder.databinding.ItemMonthlyInsightRowBinding
import org.nov0caina.sounder.detail.DetailViewModel
import org.nov0caina.sounder.music.resolve
import org.nov0caina.sounder.online.db.PlaybackRecord
import org.nov0caina.sounder.online.db.PlaybackRecordDao
import org.nov0caina.sounder.online.model.OnlineSong
import org.nov0caina.sounder.online.model.OnlineTrack
import org.nov0caina.sounder.playback.PlaySong
import org.nov0caina.sounder.playback.PlaybackViewModel
import org.nov0caina.sounder.ui.MotionPhysics
import org.nov0caina.sounder.ui.ViewBindingBottomSheetDialogFragment
import org.nov0caina.sounder.ui.attachSpringTouchFeedback
import org.nov0caina.sounder.util.systemBarInsetsCompat

/**
 * Interactive Material 3 bottom sheet summarizing the user's private, on-device monthly listening
 * habits derived solely from bounded read-only queries against `playback_records`.
 */
@AndroidEntryPoint
class MonthlyListeningBottomSheetFragment :
    ViewBindingBottomSheetDialogFragment<DialogMonthlyListeningInsightsBinding>() {

    @Inject lateinit var playbackRecordDao: PlaybackRecordDao
    private val homeModel: HomeViewModel by activityViewModels()
    private val playbackModel: PlaybackViewModel by activityViewModels()
    private val detailModel: DetailViewModel by activityViewModels()

    override fun onCreateBinding(inflater: LayoutInflater) =
        DialogMonthlyListeningInsightsBinding.inflate(inflater)

    override fun onBindingCreated(
        binding: DialogMonthlyListeningInsightsBinding,
        savedInstanceState: Bundle?,
    ) {
        super.onBindingCreated(binding, savedInstanceState)

        // Edge-to-edge bottom clearance
        val initialBottomPadding = binding.monthlyInsightsRoot.paddingBottom
        binding.monthlyInsightsRoot.setOnApplyWindowInsetsListener { view, insets ->
            view.updatePadding(bottom = initialBottomPadding + insets.systemBarInsetsCompat.bottom)
            insets
        }

        // Adaptive max width for tablet and landscape readability
        val maxContentWidthPx = (MAX_CONTENT_WIDTH_DP * resources.displayMetrics.density).toInt()
        binding.monthlyInsightsScroll.doOnLayout { scrollView ->
            val targetWidth = min(scrollView.width, maxContentWidthPx)
            if (targetWidth > 0 && binding.monthlyInsightsContent.layoutParams.width != targetWidth) {
                binding.monthlyInsightsContent.layoutParams =
                    binding.monthlyInsightsContent.layoutParams.apply { width = targetWidth }
            }
        }

        binding.monthlyInsightsHideBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)
        binding.monthlyInsightsSettingsBtn.attachSpringTouchFeedback(MotionPhysics.DEFAULT_SQUISH_SCALE)

        binding.monthlyInsightsHideBtn.setOnClickListener {
            requireActivity().supportFragmentManager.setFragmentResult(
                REQUEST_KEY_BANNER_ACTION,
                bundleOf(EXTRA_ACTION to ACTION_SNOOZE),
            )
            dismiss()
        }
        binding.monthlyInsightsSettingsBtn.setOnClickListener {
            dismiss()
            homeModel.showPersonalizeSettings()
        }

        renderState(binding, MonthlyInsightsSheetState.Loading)
        loadMonthlyInsights()
    }

    override fun onDestroyBinding(binding: DialogMonthlyListeningInsightsBinding) {
        super.onDestroyBinding(binding)
        binding.monthlyInsightsAmbientGlow.clearGlow()
        binding.monthlyInsightsHideBtn.setOnClickListener(null)
        binding.monthlyInsightsSettingsBtn.setOnClickListener(null)
    }

    private fun loadMonthlyInsights() {
        viewLifecycleOwner.lifecycleScope.launch {
            val state =
                withContext(Dispatchers.IO) {
                    val nowMs = System.currentTimeMillis()
                    val currentStartMs = PlaybackRecord.currentMonthStartMs(nowMs)
                    val previousStartMs = MonthlyListeningBannerPolicy.previousMonthStartMs(nowMs)
                    val currentRecords =
                        playbackRecordDao.getRecordsBetween(
                            fromMs = currentStartMs,
                            toMs = Long.MAX_VALUE,
                            limit = QUERY_LIMIT,
                        )
                    val previousRecords =
                        playbackRecordDao.getRecordsBetween(
                            fromMs = previousStartMs,
                            toMs = currentStartMs,
                            limit = QUERY_LIMIT,
                        )
                    withContext(Dispatchers.Default) {
                        MonthlyListeningInsightsAggregator.aggregate(
                            currentMonthRecords = currentRecords,
                            previousMonthRecords = previousRecords,
                        )
                    }
                }
            val currentBinding = binding ?: return@launch
            renderState(currentBinding, state)
        }
    }

    private fun renderState(
        binding: DialogMonthlyListeningInsightsBinding,
        state: MonthlyInsightsSheetState,
    ) {
        when (state) {
            MonthlyInsightsSheetState.Loading -> {
                binding.monthlyInsightsLoading.isVisible = true
                binding.monthlyInsightsEmpty.isVisible = false
                binding.monthlyInsightsReadyContainer.isVisible = false
            }
            MonthlyInsightsSheetState.Empty -> {
                binding.monthlyInsightsLoading.isVisible = false
                binding.monthlyInsightsEmpty.isVisible = true
                binding.monthlyInsightsReadyContainer.isVisible = false
                binding.monthlyInsightsAmbientGlow.bindData(
                    R.drawable.ic_sounder_logo,
                    "monthly_insights_empty_glow",
                )
            }
            is MonthlyInsightsSheetState.Ready -> {
                binding.monthlyInsightsLoading.isVisible = false
                binding.monthlyInsightsEmpty.isVisible = false
                binding.monthlyInsightsReadyContainer.isVisible = true
                bindInsights(binding, state.insights)
            }
        }
    }

    private fun bindInsights(
        binding: DialogMonthlyListeningInsightsBinding,
        insights: MonthlyListeningInsights,
    ) {
        val thumbnailPx = (THUMBNAIL_SIZE_DP * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val heroPx = (HERO_ART_SIZE_DP * resources.displayMetrics.density).toInt().coerceAtLeast(1)

        // Hero artwork and bounded ambient glow
        val heroUrl = insights.heroArtworkUrl
        if (!heroUrl.isNullOrBlank()) {
            binding.monthlyInsightsHeroArt.setPadding(0, 0, 0, 0)
            binding.monthlyInsightsHeroArt.imageTintList = null
            binding.monthlyInsightsHeroArt.load(heroUrl) {
                size(heroPx, heroPx)
                scale(Scale.FILL)
                crossfade(true)
                placeholder(R.drawable.ic_time_24)
                error(R.drawable.ic_time_24)
            }
            binding.monthlyInsightsAmbientGlow.bindData(heroUrl, "monthly_hero_$heroUrl")
        } else {
            binding.monthlyInsightsHeroArt.setImageResource(R.drawable.ic_time_24)
            binding.monthlyInsightsAmbientGlow.bindData(
                R.drawable.ic_sounder_logo,
                "monthly_hero_default",
            )
        }

        // Primary duration metric (locale-aware ICU formatting)
        val totalMinutes = (insights.currentMonthMs / 60_000L).toInt()
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val durationFmt = MeasureFormat.getInstance(Locale.getDefault(), MeasureFormat.FormatWidth.SHORT)
        binding.monthlyInsightsTotalValue.text =
            if (hours > 0) {
                durationFmt.formatMeasures(
                    Measure(hours, MeasureUnit.HOUR),
                    Measure(minutes, MeasureUnit.MINUTE),
                )
            } else {
                durationFmt.format(Measure(minutes, MeasureUnit.MINUTE))
            }

        // Delta vs previous month (omitted cleanly when no prior-month baseline exists)
        val delta = insights.delta
        if (delta != null) {
            binding.monthlyInsightsDeltaBadge.isVisible = true
            binding.monthlyInsightsDeltaBadge.text =
                when {
                    delta.percentChange > 0 ->
                        getString(R.string.fmt_monthly_insights_delta_up, delta.percentChange)
                    delta.percentChange < 0 ->
                        getString(R.string.fmt_monthly_insights_delta_down, -delta.percentChange)
                    else -> getString(R.string.monthly_insights_delta_same)
                }
        } else {
            binding.monthlyInsightsDeltaBadge.isVisible = false
        }

        // Active days
        binding.monthlyInsightsActiveDaysValue.text =
            getString(R.string.fmt_monthly_insights_days, insights.activeDays)

        // Peak listening time
        binding.monthlyInsightsPeakTimeValue.text =
            when (insights.peakTimeOfDay) {
                ListeningTimeBucket.MORNING -> getString(R.string.monthly_insights_time_morning)
                ListeningTimeBucket.AFTERNOON -> getString(R.string.monthly_insights_time_afternoon)
                ListeningTimeBucket.EVENING -> getString(R.string.monthly_insights_time_evening)
                ListeningTimeBucket.NIGHT, null -> getString(R.string.monthly_insights_time_night)
            }

        // Source mix
        binding.monthlyInsightsSourceValue.text =
            getString(
                R.string.fmt_monthly_insights_source_split,
                insights.localPercent,
                insights.streamPercent,
            )

        // Top 3 Artists
        val inflater = LayoutInflater.from(requireContext())
        binding.monthlyInsightsArtistsList.removeAllViews()
        binding.monthlyInsightsArtistsSection.isVisible = insights.topArtists.isNotEmpty()
        insights.topArtists.forEachIndexed { index, artist ->
            val row = ItemMonthlyInsightRowBinding.inflate(inflater, binding.monthlyInsightsArtistsList, false)
            row.insightRowRank.text = (index + 1).toString()
            row.insightRowTitle.text = artist.name
            row.insightRowSubtitle.text = getString(R.string.fmt_monthly_insights_plays, artist.playCount)
            row.insightRowActionIcon.setImageResource(R.drawable.ic_chevron_right_24)
            bindThumbnail(row.insightRowArt, artist.artworkUrl, R.drawable.ic_artist_24, thumbnailPx)
            row.root.setOnClickListener { handleArtistTap(artist) }
            binding.monthlyInsightsArtistsList.addView(row.root)
        }

        // Top 3 Tracks
        binding.monthlyInsightsTracksList.removeAllViews()
        binding.monthlyInsightsTracksSection.isVisible = insights.topTracks.isNotEmpty()
        insights.topTracks.forEachIndexed { index, track ->
            val row = ItemMonthlyInsightRowBinding.inflate(inflater, binding.monthlyInsightsTracksList, false)
            row.insightRowRank.text = (index + 1).toString()
            row.insightRowTitle.text = track.title
            val playsLabel = getString(R.string.fmt_monthly_insights_plays, track.playCount)
            row.insightRowSubtitle.text =
                if (track.artist.isNotBlank()) "${track.artist} · $playsLabel" else playsLabel
            row.insightRowActionIcon.setImageResource(R.drawable.ic_play_24)
            bindThumbnail(row.insightRowArt, track.artworkUrl, R.drawable.ic_song_24, thumbnailPx)
            row.root.setOnClickListener { handleTrackTap(track) }
            binding.monthlyInsightsTracksList.addView(row.root)
        }
    }

    private fun bindThumbnail(
        imageView: ImageView,
        artworkUrl: String?,
        fallbackRes: Int,
        sizePx: Int,
    ) {
        if (!artworkUrl.isNullOrBlank()) {
            imageView.setPadding(0, 0, 0, 0)
            imageView.imageTintList = null
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.load(artworkUrl) {
                size(sizePx, sizePx)
                scale(Scale.FILL)
                crossfade(true)
                placeholder(fallbackRes)
                error(fallbackRes)
            }
        } else {
            val pad = (10f * resources.displayMetrics.density).toInt()
            imageView.setPadding(pad, pad, pad, pad)
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageView.setImageResource(fallbackRes)
        }
    }

    private fun handleArtistTap(artist: MonthlyTopArtist) {
        val ctx = context ?: return
        val normalized = artist.name.trim().lowercase()
        val matchedArtist =
            homeModel.artistList.value.firstOrNull {
                it.name.resolve(ctx).trim().lowercase() == normalized
            }
        dismiss()
        if (matchedArtist != null) {
            detailModel.showArtist(matchedArtist)
            return
        }
        val playableQueue =
            artist.sampleTracks.mapNotNull { record ->
                if (record.sourceType == PlaybackRecord.SOURCE_STREAM && record.trackId.isNotBlank()) {
                    OnlineSong(
                        record.toOnlineTrack(),
                        Uri.parse("https://music.youtube.com/watch?v=${record.trackId}"),
                    )
                } else {
                    findLocalSong(record.title, record.artist, ctx)
                }
            }
        if (playableQueue.isNotEmpty()) {
            playbackModel.play(playableQueue)
        } else {
            requireActivity().supportFragmentManager.setFragmentResult(
                REQUEST_KEY_BANNER_ACTION,
                bundleOf(EXTRA_ACTION to ACTION_OPEN_SEARCH),
            )
        }
    }

    private fun handleTrackTap(track: MonthlyTopTrack) {
        val ctx = context ?: return
        val localMatch = findLocalSong(track.title, track.artist, ctx)
        dismiss()
        if (localMatch != null) {
            playbackModel.play(localMatch, homeModel.playWith)
            return
        }
        if (track.sourceType == PlaybackRecord.SOURCE_STREAM && track.trackId.isNotBlank()) {
            val onlineSong =
                OnlineSong(
                    OnlineTrack(
                        id = track.trackId,
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        durationMs = track.durationMs,
                        artworkUrl = track.artworkUrl,
                    ),
                    Uri.parse("https://music.youtube.com/watch?v=${track.trackId}"),
                )
            playbackModel.play(onlineSong, PlaySong.ByItself)
        } else {
            requireActivity().supportFragmentManager.setFragmentResult(
                REQUEST_KEY_BANNER_ACTION,
                bundleOf(EXTRA_ACTION to ACTION_OPEN_SEARCH),
            )
        }
    }

    private fun findLocalSong(title: String, artist: String, ctx: android.content.Context) =
        homeModel.songList.value.firstOrNull { song ->
            val songTitle = song.name.resolve(ctx).trim().lowercase()
            val titleMatch = songTitle == title.trim().lowercase()
            if (!titleMatch) return@firstOrNull false
            val targetArtist = artist.trim().lowercase()
            targetArtist.isEmpty() ||
                song.artists.any { it.name.resolve(ctx).trim().lowercase() == targetArtist }
        }

    companion object {
        const val TAG = "MonthlyListeningBottomSheet"
        const val REQUEST_KEY_BANNER_ACTION = "monthly_listening_banner_action"
        const val EXTRA_ACTION = "action"
        const val ACTION_SNOOZE = "snooze"
        const val ACTION_OPEN_SEARCH = "open_search"

        private const val QUERY_LIMIT = 5000
        private const val MAX_CONTENT_WIDTH_DP = 560f
        private const val THUMBNAIL_SIZE_DP = 44f
        private const val HERO_ART_SIZE_DP = 56f

        fun newInstance() = MonthlyListeningBottomSheetFragment()
    }
}
