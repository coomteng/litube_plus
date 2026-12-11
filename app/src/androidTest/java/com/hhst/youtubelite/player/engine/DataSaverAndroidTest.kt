@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.hhst.youtubelite.player.engine

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import com.hhst.youtubelite.browser.PageOrigin
import com.hhst.youtubelite.core.DeviceEvidence
import com.hhst.youtubelite.extension.ExtensionManager
import com.hhst.youtubelite.extension.PreferenceKeys
import com.hhst.youtubelite.extractor.*
import com.hhst.youtubelite.player.PlayerViewModel
import com.hhst.youtubelite.player.datasource.AudioSaver
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.koin.core.context.GlobalContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background data saver against a local muxed HLS ladder (no audio renditions,
 * like signed-in WEB_SAFARI): hidden → the next segments come from the 360p
 * variant without a rebuffer; audio-only mode → the audio-only file replaces
 * the source; visible again → the video comes back at the same position.
 */
class DataSaverAndroidTest {
    @Test fun mutedHlsStepsDownWhileHiddenAndSwitchesToTheAudioFile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val v720 = assets.open("player/quality-recovery/720.ts").use { it.readBytes() }
        val v360 = assets.open("player/quality-recovery/360.ts").use { it.readBytes() }
        val audio = assets.open("player/audio-original/audio.ts").use { it.readBytes() }
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        fun media(name: String, bytes: ByteArray) =
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "video/mp2t", bytes.inputStream(), bytes.size.toLong())
        fun playlist(file: String) = "#EXTM3U\n#EXT-X-TARGETDURATION:21\n#EXT-X-MEDIA-SEQUENCE:0\n" +
            List(SEGMENTS) { "#EXTINF:20.0,\n$file?s=$it" }.joinToString("\n#EXT-X-DISCONTINUITY\n") + "\n#EXT-X-ENDLIST\n"
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                hits.getOrPut(session.uri) { AtomicInteger() }.incrementAndGet()
                return when (session.uri) {
                    // Muxed ladder: every variant carries audio, no #EXT-X-MEDIA renditions.
                    "/master.m3u8" -> newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=2300000,RESOLUTION=1280x720,CODECS="avc1.42c01f,mp4a.40.2"
                        v720.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=410000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2"
                        v360.m3u8
                    """.trimIndent())
                    "/v720.m3u8" -> newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", playlist("720.ts"))
                    "/v360.m3u8" -> newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", playlist("360.ts"))
                    "/720.ts" -> media("720", v720)
                    "/360.ts" -> media("360", v360)
                    "/audio.ts" -> media("audio", audio)
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
                }
            }
        }
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        // The audio-only file is a plain progressive URL (no DASH ranges), the way
        // the resolver plays a format without sidx.
        val stream = Stream().apply {
            hlsUrl = "$base/master.m3u8"
            formats = listOf(Format(url = "$base/audio.ts?c=VISIONOS", itag = 140, audioOnly = true,
                mimeType = "audio/mp4", codec = "mp4a.40.2", bitrate = 130_000, audioTrackType = "original"))
        }
        val cache = streamCache(stream, title = "Data saver", durationSeconds = SEGMENTS * 20L)
        val engine = GlobalContext.get().get<PlaybackApi>() as PlaybackEngine
        val model = GlobalContext.get().get<PlayerViewModel>()
        val prefs = GlobalContext.get().get<ExtensionManager>()
        val keys = listOf(PreferenceKeys.ENABLE_BACKGROUND_PLAY, PreferenceKeys.REMEMBER_QUALITY,
            PreferenceKeys.REMEMBER_LAST_POSITION, PreferenceKeys.SKIP_SPONSORS, PreferenceKeys.SKIP_SELF_PROMO,
            PreferenceKeys.SKIP_POI_HIGHLIGHT, PreferenceKeys.AUDIO_ONLY_MODE)
        val previous = keys.associateWith(prefs::isEnabled)
        val extractorField = engine.javaClass.getDeclaredField("extractor").apply { isAccessible = true }
        val oldExtractor = extractorField.get(engine)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val player = engine.javaClass.getDeclaredField("player").apply { isAccessible = true }.get(engine) as ExoPlayer
        val evidence = mutableMapOf<String, Any>()
        fun await(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
            var ready = false
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync { ready = condition() }
                if (!ready) Thread.sleep(50)
            }
            if (!ready) {
                var detail = ""
                instrumentation.runOnMainSync {
                    detail = "$what timed out: state=${player.playbackState} pos=${player.currentPosition} " +
                        "buf=${player.bufferedPosition} video=${player.videoFormat?.height} hits=$hits " +
                        "disabled=${player.trackSelectionParameters.disabledTrackTypes} snap=${engine.snapshot.value}"
                }
                fail(detail)
            }
        }
        fun hit(uri: String) = hits[uri]?.get() ?: 0
        var rebuffers = 0
        val listener = object : Player.Listener {
            var ready = false
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) ready = true
                else if (ready && state == Player.STATE_BUFFERING) rebuffers++
            }
        }
        try {
            keys.forEach { prefs.setEnabled(it, it == PreferenceKeys.ENABLE_BACKGROUND_PLAY) }
            extractorField.set(engine, Extractor(GlobalContext.get().get<HttpDownloader>(), cache, scope))
            instrumentation.runOnMainSync {
                player.volume = 0f
                player.addListener(listener)
                model.onHostVisibility(true)
                model.playVideo(VideoId.watchUrl("dataSaver01"), PageOrigin.HOST)
            }
            // Visible: the ladder climbs to 720p on a local server.
            // Segments are 20 s long; count requests, the rendered height lags a segment behind.
            await("720p while visible", 30_000) { player.isPlaying && hit("/720.ts") >= 2 }
            await("read-ahead") { player.bufferedPosition - player.currentPosition > 30_000 }
            val before360 = hit("/360.ts")
            var hiddenAt = 0L
            instrumentation.runOnMainSync {
                rebuffers = 0
                hiddenAt = player.currentPosition
                model.onHostVisibility(false) // screen off
            }
            // Hidden: new segments come from 360p; the buffered 720p ones still play (no reset).
            await("360p segments while hidden", 60_000) { hit("/360.ts") >= before360 + 2 }
            var bufferedAfter = 0L
            instrumentation.runOnMainSync {
                bufferedAfter = player.bufferedPosition
                assertFalse("muxed video must stay enabled",
                    player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO))
                assertTrue("buffer kept: ${player.bufferedPosition} vs position $hiddenAt", player.bufferedPosition > hiddenAt + 20_000)
            }
            evidence["hidden_360_requests"] = hit("/360.ts") - before360
            evidence["hidden_rebuffers"] = rebuffers
            assertEquals("stepping down must not rebuffer", 0, rebuffers)

            // Audio-only mode: switches at once (no 2-minute wait) to the audio file.
            instrumentation.runOnMainSync { model.onHostVisibility(true); model.onAudioOnlyMode() }
            await("audio-only source") { engine.snapshot.value.audioOnlyActive && player.isPlaying && hit("/audio.ts") >= 1 }
            var audioPosition = 0L
            instrumentation.runOnMainSync {
                audioPosition = player.currentPosition
                assertTrue(player.currentTracks.groups.none { it.type == C.TRACK_TYPE_VIDEO })
            }
            val videoHitsDuringAudio = hit("/720.ts") + hit("/360.ts")
            Thread.sleep(3_000)
            evidence["video_requests_during_audio_only"] = hit("/720.ts") + hit("/360.ts") - videoHitsDuringAudio
            assertEquals("no video segments while audio-only", videoHitsDuringAudio, hit("/720.ts") + hit("/360.ts"))

            // Back to video, same position, ladder lifts again.
            instrumentation.runOnMainSync { model.onAudioOnlyMode() }
            await("video restored") { !engine.snapshot.value.audioOnlyActive && player.isPlaying && player.videoFormat != null }
            instrumentation.runOnMainSync {
                assertTrue("position kept: ${player.currentPosition} >= $audioPosition", player.currentPosition >= audioPosition - 1_000)
            }
            val v720 = hit("/720.ts")
            await("720p after visible", 60_000) { hit("/720.ts") > v720 }
            evidence["restored"] = true
            evidence["cap"] = AudioSaver.MUXED_HIDDEN_MAX_HEIGHT
            DeviceEvidence.writeJson("data-saver-muxed.json", evidence.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" })
        } finally {
            instrumentation.runOnMainSync {
                player.removeListener(listener)
                if (model.uiState.value.audioOnlyMode) model.onAudioOnlyMode()
                model.onMiniClose(); engine.stop(); player.volume = 1f
            }
            extractorField.set(engine, oldExtractor)
            previous.forEach { (key, value) -> prefs.setEnabled(key, value) }
            scope.cancel(); server.stop()
        }
    }

    private companion object { const val SEGMENTS = 12 }
}
