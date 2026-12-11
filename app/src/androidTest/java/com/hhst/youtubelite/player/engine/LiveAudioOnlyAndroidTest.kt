@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.hhst.youtubelite.player.engine

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import com.hhst.youtubelite.core.DeviceEvidence
import com.hhst.youtubelite.extractor.Extractor
import com.hhst.youtubelite.player.datasource.AudioSaver
import com.hhst.youtubelite.player.datasource.MediaSourceResolver
import com.hhst.youtubelite.player.datasource.StreamSelection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

/**
 * Network check for the data saver's audio-only file: a catalog extraction of
 * a real video (`-e videoId <id>`) must yield an audio-only format that
 * [AudioSaver.pickAudioOnly] accepts and that plays past 70 s (beyond the
 * ~64 s read window of non-exempt URLs) through [MediaSourceResolver.audioOnly].
 */
class LiveAudioOnlyAndroidTest {
    @Test fun catalogExtractionYieldsAPlayableAudioFile() {
        val args = InstrumentationRegistry.getArguments()
        val videoId = args.getString("videoId").orEmpty()
        assumeTrue("Supply -e videoId <id>", videoId.isNotEmpty())
        val playSeconds = (args.getString("playSeconds") ?: "75").toLong()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val extractor = GlobalContext.get().get<Extractor>()
        val resolver = GlobalContext.get().get<MediaSourceResolver>()
        val (metadata, stream) = runBlocking { extractor.awaitMedia(videoId) }
        val audio = stream.formats.filter { it.audioOnly }
        val pick = AudioSaver.pickAudioOnly(stream.formats, null)
        val summary = "formats=${stream.formats.size} audioOnly=${audio.size} " +
            "clients=${audio.map { StreamSelection.streamingClient(it.url) }.distinct()} " +
            "pick=${pick?.itag}/${pick?.bitrate}/${pick?.let { StreamSelection.streamingClient(it.url) }} exempt=${pick?.let(StreamSelection::isWindowExempt)}"
        android.util.Log.i("LiveAudioOnly", summary)
        assertNotNull("no audio-only format: $summary", pick)
        lateinit var player: ExoPlayer
        var error: String? = null
        instrumentation.runOnMainSync {
            player = ExoPlayer.Builder(instrumentation.targetContext).build().apply {
                volume = 0f
                addListener(object : Player.Listener {
                    override fun onPlayerError(e: androidx.media3.common.PlaybackException) { error = e.errorCodeName }
                })
                setMediaSource(resolver.audioOnly(pick!!, metadata, emptyList()).mediaSource, 0L)
                prepare(); play()
            }
        }
        val start = SystemClock.elapsedRealtime()
        var position = 0L
        var buffered = 0L
        try {
            while (SystemClock.elapsedRealtime() - start < (playSeconds + 30) * 1000 && error == null && position < playSeconds * 1000) {
                SystemClock.sleep(1000)
                instrumentation.runOnMainSync {
                    position = player.currentPosition
                    buffered = player.bufferedPosition
                    // Skip ahead once to read past the 64 s window quickly.
                    if (position in 5_000..20_000 && player.duration > 120_000) player.seekTo(60_000)
                }
            }
        } finally {
            instrumentation.runOnMainSync { player.release() }
        }
        val result = "{\"videoId\":\"$videoId\",\"summary\":\"$summary\",\"position\":$position,\"buffered\":$buffered,\"error\":\"$error\"}"
        android.util.Log.i("LiveAudioOnly", result)
        DeviceEvidence.writeJson("live-audio-only-$videoId.json", result)
        assertTrue("playback error $error ($summary)", error == null)
        assertTrue("reached only ${position} ms ($summary)", position >= playSeconds * 1000)
    }
}
