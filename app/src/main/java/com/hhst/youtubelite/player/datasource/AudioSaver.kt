@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.datasource

import androidx.media3.common.C
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection.AdaptationCheckpoint
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList
import com.hhst.youtubelite.extractor.Format

/**
 * How a source carries audio, which decides what saving data means while the
 * video is not visible.
 *
 * SEPARATE: audio and video load independently (DASH pair, HLS with audio
 * renditions); disabling the video track stops the video bytes.
 * MUXED: every variant carries both (HLS without renditions, muxed progressive);
 * the only lever is a smaller variant.
 * AUDIO_ONLY: nothing to save.
 */
enum class SourceKind { UNKNOWN, SEPARATE, MUXED, AUDIO_ONLY }

object AudioSaver {
    /**
     * Height cap for muxed HLS while the video is not visible. YouTube's muxed
     * ladder carries HE-AAC (mp4a.40.5) at 144p/240p and AAC-LC (mp4a.40.2)
     * from 360p up; 360p is the cheapest variant with the regular audio.
     */
    const val MUXED_HIDDEN_MAX_HEIGHT = 360

    /** Not visible this long on a muxed source: switch to the audio-only file. */
    const val AUDIO_ONLY_AFTER_MS = 120_000L

    /**
     * Variants a muxed cap allows: at or below [maxHeight]. Lower variants stay
     * allowed so a slow network can still step down instead of stalling; the
     * lowest variant stays allowed when everything is above the cap.
     */
    fun allowedUnderCap(heights: List<Int>, maxHeight: Int): BooleanArray {
        val allowed = BooleanArray(heights.size) { heights[it] <= 0 || heights[it] <= maxHeight }
        if (allowed.none { it } && heights.isNotEmpty()) allowed[heights.indices.minBy { heights[it] }] = true
        return allowed
    }

    /**
     * Audio-only file for the background switch: the current track identity,
     * a window-exempt URL first (it can be read past the ~64 s window), then
     * the highest AAC bitrate (AAC decodes everywhere), then any.
     */
    fun pickAudioOnly(formats: List<Format>, audioTrackKey: String?): Format? {
        val audio = formats.filter { it.audioOnly && it.url.isNotBlank() }
        if (audio.isEmpty()) return null
        val candidates = StreamSelection.preferPlayable(StreamSelection.audioCandidates(audio, audioTrackKey))
            .ifEmpty { StreamSelection.audioCandidates(audio, audioTrackKey) }
        val exempt = candidates.filter(StreamSelection::isWindowExempt)
        val pool = exempt.ifEmpty { candidates }
        return pool.filter { isAac(it) }.maxByOrNull { it.bitrate } ?: pool.maxByOrNull { it.bitrate }
    }

    private fun isAac(f: Format): Boolean =
        f.mimeType.contains("mp4a", true) || f.mimeType.startsWith("audio/mp4", true) ||
            (f.codec ?: "").startsWith("mp4a", true)
}

/**
 * Adaptive selection with a height cap that can change at any time without a
 * new selection. A parameter change (setMaxVideoSize) would replace the HLS
 * primary selection and force a reset that drops the buffer; here the cap only
 * marks tracks as excluded, so the chunk source steps down at its next segment
 * and back up when the cap lifts. Excluding the current track also skips
 * AdaptiveTrackSelection's rule that defers a decrease while 25 s are buffered.
 */
internal class CappableAdaptiveTrackSelection(
    group: TrackGroup,
    tracks: IntArray,
    type: Int,
    bandwidthMeter: BandwidthMeter,
    adaptationCheckpoints: List<AdaptationCheckpoint>,
    private val cap: () -> Int,
) : AdaptiveTrackSelection(
    group, tracks, type, bandwidthMeter,
    DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
    DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
    DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
    DEFAULT_MAX_WIDTH_TO_DISCARD,
    DEFAULT_MAX_HEIGHT_TO_DISCARD,
    DEFAULT_BANDWIDTH_FRACTION,
    DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
    adaptationCheckpoints,
    Clock.DEFAULT,
) {
    private var cachedCap = Int.MAX_VALUE
    private var cachedAllowed: BooleanArray? = null

    private fun allowed(): BooleanArray? {
        val maxHeight = cap()
        if (maxHeight == Int.MAX_VALUE) return null
        if (maxHeight != cachedCap || cachedAllowed == null) {
            cachedCap = maxHeight
            cachedAllowed = AudioSaver.allowedUnderCap(List(length()) { getFormat(it).height }, maxHeight)
        }
        return cachedAllowed
    }

    override fun isTrackExcluded(index: Int, nowMs: Long): Boolean =
        super.isTrackExcluded(index, nowMs) || allowed()?.get(index) == false
}

/**
 * Adaptive factory whose video selections honour [cap]. Inactive (and
 * identical to the default factory) while the cap is [Int.MAX_VALUE]; the
 * engine raises it only for muxed sources while the video is not visible.
 */
internal class CappableSelectionFactory(private val cap: () -> Int) : AdaptiveTrackSelection.Factory() {
    override fun createAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptationCheckpoint>,
    ): AdaptiveTrackSelection =
        if (group.type == C.TRACK_TYPE_VIDEO) {
            CappableAdaptiveTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints, cap)
        } else {
            super.createAdaptiveTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints)
        }
}
