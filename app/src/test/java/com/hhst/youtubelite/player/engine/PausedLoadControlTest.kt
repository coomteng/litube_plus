package com.hhst.youtubelite.player.engine

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class PausedLoadControlTest {
    private class Recording(private val wants: Boolean) : LoadControl {
        var asked = 0
        override fun getAllocator(playerId: PlayerId): Allocator = throw UnsupportedOperationException()
        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean { asked++; return wants }
        override fun getBackBufferDurationUs(playerId: PlayerId): Long = 1234
    }

    private fun params(playing: Boolean, bufferedMs: Long) = LoadControl.Parameters(
        PlayerId.UNSET, Timeline.EMPTY, MediaSource.MediaPeriodId(Any()), 0, bufferedMs * 1000, 1f, playing, false, 0, 0,
    )

    @Test fun `paused stops loading once a few seconds are buffered`() {
        val control = PausedLoadControl(Recording(wants = true))
        assertTrue(control.shouldContinueLoading(params(playing = false, bufferedMs = 1_000)))
        assertFalse(control.shouldContinueLoading(params(playing = false, bufferedMs = 5_000)))
        assertFalse(control.shouldContinueLoading(params(playing = false, bufferedMs = 40_000)))
    }

    @Test fun `playing defers to the wrapped control`() {
        val wants = Recording(wants = true)
        assertTrue(PausedLoadControl(wants).shouldContinueLoading(params(playing = true, bufferedMs = 40_000)))
        assertFalse(PausedLoadControl(Recording(wants = false)).shouldContinueLoading(params(playing = true, bufferedMs = 1_000)))
    }

    @Test fun `other calls reach the wrapped control`() {
        assertEquals(1234L, PausedLoadControl(Recording(wants = true)).getBackBufferDurationUs(PlayerId.UNSET))
    }
}
