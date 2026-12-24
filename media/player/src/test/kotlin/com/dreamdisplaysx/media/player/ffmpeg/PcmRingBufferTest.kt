package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins [PcmRingBuffer] — the rolling decoded-audio window attached to a replay snapshot.
 */
class PcmRingBufferTest {

    private fun frames(count: Int, start: Int = 0): ByteArray {
        val data = ByteArray(count * 4) // stereo s16 = 4 bytes per frame
        for (i in 0 until count) {
            val v = start + i
            data[i * 4] = (v and 0xFF).toByte()
            data[i * 4 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return data
    }

    @Test
    fun `tail returns the most recent frames in order`() {
        val ring = PcmRingBuffer(1_000_000_000L) // 1 second = 44100 frames
        ring.append(frames(100, 0))
        ring.append(frames(50, 100))
        // 1 second of capacity covers everything retained (150 frames).
        val all = ring.tail(1_000_000_000L)!!
        assertEquals(150 * 4, all.size)
        // Oldest frame is 0, newest is 149: no reordering and no lost tail.
        assertEquals(0, (all[0].toInt() and 0xFF) or ((all[1].toInt() and 0xFF) shl 8))
        val lastIdx = 149 * 4
        assertEquals(149, (all[lastIdx].toInt() and 0xFF) or ((all[lastIdx + 1].toInt() and 0xFF) shl 8))
    }

    @Test
    fun `capacity drops the oldest frames when appended past the window`() {
        val ring = PcmRingBuffer(100_000_000L)
        val oneSecond = 44100
        // 100ms ≈ 4410 frames. Append 3 blocks of 3000 frames → 9000 frames.
        ring.append(frames(3000, 0))
        ring.append(frames(3000, 3000))
        ring.append(frames(3000, 6000))
        val all = ring.tail(10_000_000_000L)!!
        // Frame values in the retained window must be the contiguous tail of the stream.
        val totalFrames = all.size / 4
        assertTrue(totalFrames <= 4410, "retained $totalFrames frames > capacity")
        // Newest frame is 8999 (last appended); verify the highest value present.
        val lastFrameIdx = (totalFrames - 1) * 4
        val lastValue = (all[lastFrameIdx].toInt() and 0xFF) or
            ((all[lastFrameIdx + 1].toInt() and 0xFF) shl 8)
        assertEquals(8999, lastValue)
    }

    @Test
    fun `a huge append keeps only its tail`() {
        val ring = PcmRingBuffer(50_000_000L) // ≈ 2205 frames
        ring.append(frames(10_000, 0))
        val all = ring.tail(10_000_000_000L)!!
        val totalFrames = all.size / 4
        assertTrue(totalFrames <= 2205)
        val lastIdx = (totalFrames - 1) * 4
        val lastValue = (all[lastIdx].toInt() and 0xFF) or
            ((all[lastIdx + 1].toInt() and 0xFF) shl 8)
        assertEquals(9999, lastValue)
    }

    @Test
    fun `tail refuses non-positive durations and an empty buffer`() {
        val ring = PcmRingBuffer(100_000_000L)
        assertNull(ring.tail(0L))
        assertNull(ring.tail(-5L))
        assertNull(ring.tail(100_000_000L))
        ring.append(frames(10, 0))
        assertTrue(ring.hasData)
        ring.clear()
        assertNull(ring.tail(100_000_000L))
    }

    @Test
    fun `partial frames are trimmed rather than replayed mid-sample`() {
        val ring = PcmRingBuffer(100_000_000L)
        ring.append(byteArrayOf(1, 2, 3, 4, 5)) // 1 frame + 1 stray byte
        val all = ring.tail(100_000_000L)!!
        assertEquals(4, all.size)
    }
}
