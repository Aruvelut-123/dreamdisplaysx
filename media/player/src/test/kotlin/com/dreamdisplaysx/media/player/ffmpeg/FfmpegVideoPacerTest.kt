package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.media.player.pipeline.FrameSurface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FfmpegVideoPacerTest {

    private val ms = 1_000_000L

    @Test
    fun `initialPtsOffset ignores small deltas, SHOW_NOW, and negative clocks`() {
        assertEquals(0L, FfmpegVideoPacer.initialPtsOffset(FrameSurface.SHOW_NOW, 0L))
        assertEquals(0L, FfmpegVideoPacer.initialPtsOffset(10_000 * ms, -1L))
        assertEquals(0L, FfmpegVideoPacer.initialPtsOffset(1_000 * ms, 0L))
        assertEquals(0L, FfmpegVideoPacer.initialPtsOffset(5_000 * ms, 0L))
    }

    @Test
    fun `initialPtsOffset anchors large live epoch offsets`() {
        val offset = FfmpegVideoPacer.initialPtsOffset(firstFramePtsNanos = 60_000 * ms, clockNanos = 2_000 * ms)
        assertEquals(58_000 * ms, offset)
    }

    @Test
    fun `awaitFrameSlot returns immediately when frame is due or behind`() {
        var parked = 0
        assertTrue(
            FfmpegVideoPacer.awaitFrameSlot(
                alignedPtsNanos = 1_000 * ms,
                clockNanos = { 960 * ms },
                isAborted = { false },
                park = { parked++ },
            ),
        )
        assertTrue(
            FfmpegVideoPacer.awaitFrameSlot(
                alignedPtsNanos = 1_000 * ms,
                clockNanos = { 1_500 * ms },
                isAborted = { false },
                park = { parked++ },
            ),
        )
        assertEquals(0, parked)
    }

    @Test
    fun `awaitFrameSlot parks in slices until clock reaches frame lead window`() {
        val clock = AtomicLong(0L)
        val wall = AtomicLong(0L)
        val parkSlices = ArrayList<Long>()
        val ok = FfmpegVideoPacer.awaitFrameSlot(
            alignedPtsNanos = 70 * ms,
            clockNanos = clock::get,
            isAborted = { false },
            leadNs = 40 * ms,
            maxWaitNs = 1_500 * ms,
            nanoTime = wall::get,
            park = { slice ->
                parkSlices += slice
                clock.addAndGet(slice)
                wall.addAndGet(slice)
            },
        )
        assertTrue(ok)
        assertEquals(listOf(10 * ms, 10 * ms, 10 * ms), parkSlices)
    }

    @Test
    fun `awaitFrameSlot returns false when aborted mid-wait`() {
        val aborted = AtomicBoolean(false)
        val parks = AtomicInteger(0)
        val ok = FfmpegVideoPacer.awaitFrameSlot(
            alignedPtsNanos = 500 * ms,
            clockNanos = { 0L },
            isAborted = aborted::get,
            park = {
                if (parks.incrementAndGet() >= 2) aborted.set(true)
            },
        )
        assertFalse(ok)
        assertEquals(2, parks.get())
    }

    @Test
    fun `awaitFrameSlot yields early for muxed audio refill`() {
        val yieldFlag = AtomicBoolean(false)
        val parks = AtomicInteger(0)
        val ok = FfmpegVideoPacer.awaitFrameSlot(
            alignedPtsNanos = 500 * ms,
            clockNanos = { 0L },
            isAborted = { false },
            shouldYieldForAudio = yieldFlag::get,
            park = {
                parks.incrementAndGet()
                yieldFlag.set(true)
            },
        )
        assertTrue(ok)
        assertEquals(1, parks.get())
    }

    @Test
    fun `awaitFrameSlot bounds wait when clock stalls`() {
        val wall = AtomicLong(0L)
        val ok = FfmpegVideoPacer.awaitFrameSlot(
            alignedPtsNanos = 10_000 * ms,
            clockNanos = { 0L },
            isAborted = { false },
            maxWaitNs = 50 * ms,
            nanoTime = wall::get,
            park = { wall.addAndGet(it) },
        )
        assertTrue(ok)
        assertTrue(wall.get() >= 50 * ms)
    }

    @Test
    fun `awaitFrameSlot restores interrupt bit and returns false`() {
        try {
            val ok = FfmpegVideoPacer.awaitFrameSlot(
                alignedPtsNanos = 500 * ms,
                clockNanos = { 0L },
                isAborted = { false },
                park = { Thread.currentThread().interrupt() },
            )
            assertFalse(ok)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
