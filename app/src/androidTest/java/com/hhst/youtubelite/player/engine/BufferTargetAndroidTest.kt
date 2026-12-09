package com.hhst.youtubelite.player.engine

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.hhst.youtubelite.player.datasource.PlayerDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hhst.youtubelite.core.DeviceEvidence
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Real ExoPlayer + the production [playbackLoadControl] against a local
 * HTTP file. Supply `-e mediaUrl <url>`; optional `-e seconds 20,120`,
 * `-e playSeconds 90`, `-e label low`.
 *
 * Per target it reports the steady-state read-ahead (buffered − position)
 * and checks it stays within [target − 1 s, target + 10 s + 2 s], or below
 * it only when the byte budget stopped loading first.
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class BufferTargetAndroidTest {
    @Test fun readAheadFollowsTheUserTarget() {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("mediaUrl").orEmpty()
        assumeTrue("Supply -e mediaUrl <url>", url.isNotEmpty())
        val targets = (args.getString("seconds") ?: "20,120").split(",").map { it.trim().toInt() }
        val playMs = (args.getString("playSeconds") ?: "90").toLong() * 1000
        val label = args.getString("label") ?: "media"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val heap = Runtime.getRuntime().maxMemory()
        val results = mutableListOf<String>()

        for (target in targets) {
            val failure = AtomicReference<String>()
            lateinit var player: ExoPlayer
            instrumentation.runOnMainSync {
                player = ExoPlayer.Builder(instrumentation.targetContext)
                    .setLoadControl(playbackLoadControl(heap) { target })
                    .build().apply {
                        volume = 0f
                        addListener(object : Player.Listener {
                            override fun onPlayerError(error: PlaybackException) { failure.set(error.errorCodeName) }
                        })
                        // Same check interval as production progressive sources (MediaSourceResolver).
                        setMediaSource(ProgressiveMediaSource.Factory(DefaultDataSource.Factory(instrumentation.targetContext))
                            .setContinueLoadingCheckIntervalBytes(PlayerDataSource.PROGRESSIVE_LOAD_INTERVAL_BYTES)
                            .createMediaSource(MediaItem.fromUri(url)))
                        prepare(); play()
                    }
            }
            val samples = mutableListOf<Long>()
            var rebuffers = 0
            var wasReady = false
            var peakHeap = 0L
            val start = SystemClock.elapsedRealtime()
            try {
                while (SystemClock.elapsedRealtime() - start < playMs && failure.get() == null) {
                    SystemClock.sleep(1000)
                    val ahead = AtomicReference<Long>()
                    instrumentation.runOnMainSync {
                        if (player.playbackState == Player.STATE_READY) wasReady = true
                        else if (wasReady && player.playbackState == Player.STATE_BUFFERING) rebuffers++
                        ahead.set(player.bufferedPosition - player.currentPosition)
                    }
                    samples += ahead.get()
                    val rt = Runtime.getRuntime(); peakHeap = maxOf(peakHeap, rt.totalMemory() - rt.freeMemory())
                }
            } finally {
                instrumentation.runOnMainSync { player.release() }
            }
            assertNull("player error at target $target", failure.get())
            // Steady state: the last third of the run, once the first fill is done.
            val steady = samples.takeLast(maxOf(1, samples.size / 3))
            val maxAhead = samples.max(); val steadyMin = steady.min(); val steadyMax = steady.max()
            val budget = mediaBufferBudgetBytes(heap, target)
            results += """{"label":"$label","target":$target,"maxAheadMs":$maxAhead,"steadyMinMs":$steadyMin,"steadyMaxMs":$steadyMax,""" +
                """"rebuffers":$rebuffers,"budgetBytes":$budget,"heapLimit":$heap,"peakHeapUsed":$peakHeap,"samples":${samples.size}}"""
            android.util.Log.i("BufferTarget", results.last())
            val upper = (target + BUFFER_HYSTERESIS_US / 1_000_000 + 2) * 1000
            assertTrue("read-ahead ${maxAhead}ms overshot target $target s", maxAhead <= upper)
            assertTrue("rebuffered $rebuffers times on a local server", rebuffers == 0)
            // Below target is fine only if bytes ran out first; low-bitrate media must reach it.
            if (label == "low") assertTrue("steady read-ahead ${steadyMin}ms never reached target $target s",
                steadyMin >= (target - 1) * 1000L)
        }
        DeviceEvidence.writeJson("buffer-target-$label.json", "[" + results.joinToString(",") + "]")
    }
}
