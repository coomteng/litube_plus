package com.hhst.youtubelite.player.datasource

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format as MediaFormat
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.hhst.youtubelite.extractor.Format
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class AudioSaverTest {

    // YouTube's muxed WEB_SAFARI ladder (app/src/test/resources/hls/web_safari_signed_in_Q1EoisvxUQw.m3u8).
    private val muxed = listOf(
        Triple(1080, 3_190_848, "mp4a.40.2,avc1.640028"),
        Triple(720, 1_991_527, "mp4a.40.2,avc1.4D401F"),
        Triple(480, 717_976, "mp4a.40.2,avc1.4D401E"),
        Triple(360, 409_717, "mp4a.40.2,avc1.4D401E"),
        Triple(240, 208_032, "mp4a.40.5,avc1.4D4015"),
        Triple(144, 132_491, "mp4a.40.5,avc1.4D400C"),
    ).map { (height, bitrate, codecs) ->
        MediaFormat.Builder().setId("$height").setCodecs(codecs).setSampleMimeType(MimeTypes.VIDEO_H264)
            .setHeight(height).setWidth(height * 16 / 9).setAverageBitrate(bitrate).setPeakBitrate(bitrate).build()
    }

    private class FixedMeter(private val estimate: Long) : BandwidthMeter {
        override fun getBitrateEstimate() = estimate
        override fun getTransferListener(): TransferListener? = null
        override fun addEventListener(eventHandler: Handler, eventListener: BandwidthMeter.EventListener) = Unit
        override fun removeEventListener(eventListener: BandwidthMeter.EventListener) = Unit
    }

    private fun selection(cap: () -> Int, estimate: Long = 50_000_000): ExoTrackSelection {
        val group = TrackGroup(*muxed.toTypedArray())
        val definition = ExoTrackSelection.Definition(group, *IntArray(muxed.size) { it })
        return CappableSelectionFactory(cap).createTrackSelections(arrayOf(definition), FixedMeter(estimate),
            MediaSource.MediaPeriodId("p", 0), Timeline.EMPTY)[0]!!.also { it.enable() }
    }

    private fun ExoTrackSelection.update(bufferedUs: Long = 0) =
        updateSelectedTrack(0, bufferedUs, C.TIME_UNSET, emptyList(), arrayOf<MediaChunkIterator>())

    @Test fun capAllowsOnlyHeightsAtOrBelowIt() {
        assertArrayEquals(booleanArrayOf(false, false, false, true, true, true),
            AudioSaver.allowedUnderCap(listOf(1080, 720, 480, 360, 240, 144), 360))
    }

    @Test fun capNeverExcludesEverything() {
        assertArrayEquals(booleanArrayOf(false, true), AudioSaver.allowedUnderCap(listOf(720, 480), 360))
    }

    @Test fun uncappedIsTheDefaultAdaptiveChoice() {
        val selection = selection({ Int.MAX_VALUE })
        selection.update()
        assertEquals(1080, selection.selectedFormat.height)
    }

    /** The cap moves on the same selection object: no new selection, so HLS keeps its buffer. */
    @Test fun capChangesTakeEffectOnTheSameSelection() {
        var cap = Int.MAX_VALUE
        val selection = selection({ cap })
        selection.update()
        assertEquals(1080, selection.selectedFormat.height)

        cap = AudioSaver.MUXED_HIDDEN_MAX_HEIGHT
        // 50 s buffered: a plain AdaptiveTrackSelection would defer the decrease (>= 25 s).
        selection.update(bufferedUs = 50_000_000)
        assertEquals(360, selection.selectedFormat.height)
        assertEquals("mp4a.40.2,avc1.4D401E", selection.selectedFormat.codecs)

        cap = Int.MAX_VALUE
        selection.update(bufferedUs = 50_000_000)
        assertEquals(1080, selection.selectedFormat.height)
    }

    @Test fun cappedSelectionStillStepsDownOnASlowNetwork() {
        val selection = selection({ AudioSaver.MUXED_HIDDEN_MAX_HEIGHT }, estimate = 200_000)
        selection.update()
        assertTrue(selection.selectedFormat.height < 360)
    }

    @Test fun audioGroupsKeepTheDefaultSelection() {
        val audio = listOf(128_000, 48_000).map {
            MediaFormat.Builder().setId("$it").setSampleMimeType(MimeTypes.AUDIO_AAC).setAverageBitrate(it).build()
        }
        val group = TrackGroup(*audio.toTypedArray())
        val created = CappableSelectionFactory { 360 }.createTrackSelections(
            arrayOf(ExoTrackSelection.Definition(group, 0, 1)), FixedMeter(50_000_000),
            MediaSource.MediaPeriodId("p", 0), Timeline.EMPTY)[0]!!
        assertTrue(created !is CappableAdaptiveTrackSelection)
    }

    private fun audio(itag: Int, mime: String, bitrate: Int, client: String, type: String? = "original") = Format(
        url = "https://rr1.googlevideo.com/videoplayback?itag=$itag&c=$client", itag = itag, audioOnly = true,
        mimeType = mime, codec = if (mime.contains("mp4")) "mp4a.40.2" else "opus", bitrate = bitrate,
        audioTrackType = type, audioLocale = "en",
    )

    @Test fun audioOnlyPrefersWindowExemptAac() {
        val formats = listOf(
            audio(251, "audio/webm", 160_000, "VISIONOS"),
            audio(140, "audio/mp4", 130_000, "VISIONOS"),
            audio(140, "audio/mp4", 130_000, "WEB"),
            Format(url = "https://x/videoplayback?itag=18&c=VISIONOS", itag = 18, height = 360),
        )
        val pick = AudioSaver.pickAudioOnly(formats, null)!!
        assertEquals(140, pick.itag)
        assertEquals("VISIONOS", StreamSelection.streamingClient(pick.url))
    }

    @Test fun audioOnlyKeepsTheOriginalTrackOverDubs() {
        val formats = listOf(
            audio(140, "audio/mp4", 130_000, "VISIONOS", type = "dubbed-auto"),
            audio(139, "audio/mp4", 48_000, "VISIONOS", type = "original"),
        )
        assertEquals(139, AudioSaver.pickAudioOnly(formats, null)!!.itag)
    }

    @Test fun noAudioOnlyFormat() {
        assertNull(AudioSaver.pickAudioOnly(listOf(Format(url = "u", itag = 18, height = 360)), null))
    }
}
