package com.hhst.youtubelite.player.engine

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocation
import androidx.media3.exoplayer.upstream.Allocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class BufferTargetLoadControlTest {
    private class FixedAllocator(var bytes: Int = 0) : Allocator {
        override fun allocate(): Allocation = throw UnsupportedOperationException()
        override fun release(allocation: Allocation) = Unit
        override fun release(allocationNode: Allocator.AllocationNode) = Unit
        override fun trim() = Unit
        override fun getTotalBytesAllocated(): Int = bytes
        override fun getIndividualAllocationLength(): Int = 65536
    }

    private class Delegate(var wants: Boolean = true, val allocator: FixedAllocator = FixedAllocator()) : LoadControl {
        override fun getAllocator(playerId: PlayerId): Allocator = allocator
        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = wants
        override fun getBackBufferDurationUs(playerId: PlayerId): Long = 0
    }

    private fun params(bufferedS: Long) = LoadControl.Parameters(
        PlayerId.UNSET, Timeline.EMPTY, MediaSource.MediaPeriodId(Any()), 0, bufferedS * 1_000_000, 1f, true, false, 0, 0,
    )

    @Test fun `loads up to target plus hysteresis then waits until below target`() {
        val control = BufferTargetLoadControl(Delegate(), { 20 }, { Int.MAX_VALUE })
        assertTrue(control.shouldContinueLoading(params(5)))
        assertTrue(control.shouldContinueLoading(params(25)))   // still filling
        assertFalse(control.shouldContinueLoading(params(30)))  // target + 10 s reached
        assertFalse(control.shouldContinueLoading(params(25)))  // drains without loading
        assertTrue(control.shouldContinueLoading(params(19)))   // below target again
    }

    @Test fun `a new target applies on the next call`() {
        var target = 20
        val control = BufferTargetLoadControl(Delegate(), { target }, { Int.MAX_VALUE })
        assertFalse(control.shouldContinueLoading(params(40)))
        target = 120
        assertTrue(control.shouldContinueLoading(params(40)))
    }

    @Test fun `byte budget and delegate both stop loading`() {
        val delegate = Delegate()
        val control = BufferTargetLoadControl(delegate, { 120 }, { 1000 })
        assertTrue(control.shouldContinueLoading(params(10)))
        delegate.allocator.bytes = 1000
        assertFalse(control.shouldContinueLoading(params(10)))
        delegate.allocator.bytes = 0
        delegate.wants = false
        assertFalse(control.shouldContinueLoading(params(10)))
    }

    @Test fun `budget keeps the base up to 60 s and is capped above`() {
        val heap = 384L * 1024 * 1024
        val base = mediaBufferBudgetBytes(heap)
        assertEquals(base, mediaBufferBudgetBytes(heap, 10))
        assertEquals(base, mediaBufferBudgetBytes(heap, 60))
        assertEquals(base * 2, mediaBufferBudgetBytes(heap, 120))   // 48 MB * 2 = 96 MB < heap/4
        val big = 2048L * 1024 * 1024
        assertEquals(MAX_BUFFER_BYTES.toInt(), mediaBufferBudgetBytes(big, 120))
        val small = 128L * 1024 * 1024
        assertTrue(mediaBufferBudgetBytes(small, 120) <= small / 4)
    }
}
