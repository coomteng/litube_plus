@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.hhst.youtubelite.player.engine

import android.content.Intent
import android.net.Uri
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.hhst.youtubelite.MainActivity
import com.hhst.youtubelite.browser.PageOrigin
import com.hhst.youtubelite.core.DeviceEvidence
import com.hhst.youtubelite.extension.ExtensionManager
import com.hhst.youtubelite.extension.PreferenceKeys
import com.hhst.youtubelite.extractor.VideoId
import com.hhst.youtubelite.player.PlayerViewModel
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

/**
 * Real YouTube video in the real app (`-e videoId <id>`, optional `-e seconds 60`):
 * bytes over [seconds] with the video showing, then with audio-only mode, then
 * with the video back. Audio-only must cost a small fraction of video.
 */
class LiveDataSaverAndroidTest {
    @Test fun audioOnlyModeCutsTheDataOfARealVideo() {
        val args = InstrumentationRegistry.getArguments()
        val videoId = args.getString("videoId").orEmpty()
        assumeTrue("Supply -e videoId <id>", videoId.isNotEmpty())
        val seconds = (args.getString("seconds") ?: "60").toLong()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val engine = GlobalContext.get().get<PlaybackApi>() as PlaybackEngine
        val model = GlobalContext.get().get<PlayerViewModel>()
        val prefs = GlobalContext.get().get<ExtensionManager>()
        val player = engine.javaClass.getDeclaredField("player").apply { isAccessible = true }.get(engine) as ExoPlayer
        val wasMode = prefs.isEnabled(PreferenceKeys.AUDIO_ONLY_MODE)
        val wasBuffer = prefs.bufferSeconds()
        prefs.setEnabled(PreferenceKeys.AUDIO_ONLY_MODE, false)
        // A short read-ahead makes the windows reflect steady-state download, not a leftover buffer.
        prefs.setBufferSeconds((args.getString("buffer") ?: "20").toInt())
        val uid = Process.myUid()
        fun rx() = TrafficStats.getUidRxBytes(uid)
        fun await(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
            var ready = false
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync { ready = condition() }
                if (!ready) Thread.sleep(100)
            }
            assertTrue("$what timed out: ${engine.snapshot.value}", ready)
        }
        fun window(): Long { val start = rx(); Thread.sleep(seconds * 1000); return rx() - start }
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW,
            Uri.parse(VideoId.watchUrl(videoId)), app, MainActivity::class.java))
        try {
            instrumentation.runOnMainSync { model.playVideo(VideoId.watchUrl(videoId), PageOrigin.HOST) }
            await("playing") { player.isPlaying && player.videoFormat != null }
            Thread.sleep(15_000) // first fill, not measured
            val video = window()
            var videoHeight = 0
            instrumentation.runOnMainSync { videoHeight = player.videoFormat?.height ?: 0; model.onAudioOnlyMode() }
            await("audio only") {
                val snapshot = engine.snapshot.value
                player.isPlaying && (snapshot.audioOnlyActive || player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO))
            }
            var how = ""
            instrumentation.runOnMainSync {
                how = if (engine.snapshot.value.audioOnlyActive) "audio_file" else "video_track_disabled"
            }
            Thread.sleep(10_000) // the buffered video that was already loaded plays out
            val audio = window()
            instrumentation.runOnMainSync { model.onAudioOnlyMode() }
            await("video back") { player.isPlaying && player.videoFormat != null && !engine.snapshot.value.audioOnlyActive }
            val result = "{\"videoId\":\"$videoId\",\"seconds\":$seconds,\"video_rx\":$video,\"video_height\":$videoHeight," +
                "\"audio_only_rx\":$audio,\"audio_only_via\":\"$how\"}"
            android.util.Log.i("LiveDataSaver", result)
            DeviceEvidence.writeJson("live-data-saver-$videoId.json", result)
            assertTrue("audio-only $audio bytes vs video $video bytes", audio * 3 < video)
        } finally {
            instrumentation.runOnMainSync {
                if (model.uiState.value.audioOnlyMode) model.onAudioOnlyMode()
                model.onMiniClose(); engine.stop()
            }
            prefs.setEnabled(PreferenceKeys.AUDIO_ONLY_MODE, wasMode)
            prefs.setBufferSeconds(wasBuffer)
            scenario.close()
        }
    }
}
