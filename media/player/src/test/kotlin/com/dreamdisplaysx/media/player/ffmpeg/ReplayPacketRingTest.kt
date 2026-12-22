package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the pure-JVM half of the soft-unload replay cache: the packet ring
 * (rolling window + snapshot framing) and the PCM ring.
 *
 * These classes cannot decode video in a unit test, but every byte-level rule
 * they enforce is what decides whether a reappearing display shows the right
 * second of video instead of black or garbage:
 *  - the snapshot must begin at a keyframe;
 *  - it must drop out-of-window packets and never exceed the byte budget;
 *  - the serializer and parser must round-trip exactly.
 */
class ReplayPacketRingTest {

    @Test
    fun `snapshot trims the prefix before the oldest keyframe`() {
        val ring = ReplayPacketRing(windowNanos = 10_000_000_000L, maxBytes = 1_000_000)
        ring.add(byteArrayOf(9), 0L, keyframe = false) // inter frame before any keyframe
        ring.add(byteArrayOf(1), 100L, keyframe = true)
        ring.add(byteArrayOf(2), 200L, keyframe = false)
        ring.add(byteArrayOf(3), 300L, keyframe = false)

        val snap = ring.snapshot()
        assertNotNull(snap)
        val parsed = ReplayPacketRing.parse(snap!!)
        assertNotNull(parsed)
        // The pre-keyframe packet is gone; the rest starts at the keyframe.
        assertEquals(3, parsed!!.packets.size)
        assertTrue(parsed.packets[0].keyframe)
        assertEquals(100L, parsed.packets[0].ptsMicros)
        assertEquals(100L, parsed.startPtsMicros)
        assertEquals(300L, parsed.endPtsMicros)
    }

    @Test
    fun `snapshot is null when the window loses every keyframe`() {
        val ring = ReplayPacketRing(windowNanos = 1_000_000L, maxBytes = 1_000_000)
        ring.add(byteArrayOf(1), 0L, keyframe = true)
        // Push far beyond the window so the keyframe falls out.
        ring.add(byteArrayOf(2), 5_000_000L, keyframe = false)
        // The ring drops its keyframe and (by its own rule) the undecodable remainder.
        assertNull(ring.snapshot())
    }

    @Test
    fun `byte budget evicts oldest packets first`() {
        val ring = ReplayPacketRing(windowNanos = 60_000_000_000L, maxBytes = 10)
        ring.add(ByteArray(4), 0L, keyframe = true)
        ring.add(ByteArray(4), 10L, keyframe = false)
        ring.add(ByteArray(4), 20L, keyframe = false) // over budget: evicts first
        assertTrue(ring.retainedBytes() <= 10, "retained=${ring.retainedBytes()}")
        // The oldest (keyframe) was evicted, so the remainder has no keyframe and
        // snapshot() must refuse instead of returning an undecodable blob.
        assertNull(ring.snapshot())
    }

    @Test
    fun `byte budget keeps a decodable window when a newer keyframe survives`() {
        val ring = ReplayPacketRing(windowNanos = 60_000_000_000L, maxBytes = 12)
        ring.add(ByteArray(4), 0L, keyframe = true)
        ring.add(ByteArray(4), 10L, keyframe = true) // newer keyframe
        ring.add(ByteArray(4), 20L, keyframe = false) // total 12, fits
        ring.add(ByteArray(4), 30L, keyframe = false) // evicts the first keyframe
        val parsed = ReplayPacketRing.parse(ring.snapshot()!!)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.packets.size)
        assertEquals(10L, parsed.startPtsMicros)
        assertTrue(parsed.packets[0].keyframe)
    }

    @Test
    fun `serializer round-trips payloads and timestamps exactly`() {
        val ring = ReplayPacketRing(windowNanos = 10_000_000_000L, maxBytes = 1_000_000)
        ring.add(byteArrayOf(10, 11, 12, 13), 1_000L, keyframe = true)
        ring.add(byteArrayOf(20, 21), 2_000L, keyframe = false)
        ring.add(byteArrayOf(30), Long.MIN_VALUE, keyframe = false) // unknown PTS

        val parsed = ReplayPacketRing.parse(ring.snapshot()!!)!!
        assertEquals(3, parsed.packets.size)
        assertArrayEquals(byteArrayOf(10, 11, 12, 13), parsed.packets[0].data)
        assertEquals(1_000L, parsed.packets[0].ptsMicros)
        assertTrue(parsed.packets[0].keyframe)
        assertArrayEquals(byteArrayOf(20, 21), parsed.packets[1].data)
        assertFalse(parsed.packets[1].keyframe)
        assertEquals(Long.MIN_VALUE, parsed.packets[2].ptsMicros)
        assertFalse(parsed.packets[2].keyframe)
    }

    @Test
    fun `parser rejects garbage and truncated input`() {
        assertNull(ReplayPacketRing.parse(ByteArray(0)))
        assertNull(ReplayPacketRing.parse(byteArrayOf(1, 2, 3)))
        val circular = ReplayPacketRing(windowNanos = 1_000_000_000L, maxBytes = 1_000)
        circular.add(byteArrayOf(1), 0L, keyframe = true)
        val good = circular.snapshot()!!
        assertNull(ReplayPacketRing.parse(good.copyOf(good.size - 2)))
        assertNull(ReplayPacketRing.parse(good.copyOf().also { it[0] = 0 }))
    }

    @Test
    fun `an empty ring produces no snapshot`() {
        assertNull(ReplayPacketRing(windowNanos = 1_000_000_000L, maxBytes = 1_000).snapshot())
    }

    @Test
    fun `clear discards retained packets and timestamps`() {
        val ring = ReplayPacketRing(windowNanos = 1_000_000_000L, maxBytes = 1_000)
        ring.add(byteArrayOf(1), 1_000L, keyframe = true)
        ring.clear()
        assertEquals(0, ring.size())
        assertEquals(0L, ring.retainedBytes())
        assertNull(ring.snapshot())
    }

    @Test
    fun `replay snapshot wraps stream metadata around the packet ring`() {
        val ring = ReplayPacketRing(windowNanos = 1_000_000_000L, maxBytes = 1_000)
        ring.add(byteArrayOf(7, 8), 500L, keyframe = true)
        val ringBytes = ring.snapshot()!!
        val encoded = ReplaySnapshot.encode(
            width = 1920, height = 1080, codecName = "h264",
            extradata = byteArrayOf(0x01, 0x64, 0x00), ringSnapshot = ringBytes,
        )
        assertNotNull(encoded)
        val content = ReplaySnapshot.decode(encoded!!)!!
        assertEquals(1920, content.width)
        assertEquals(1080, content.height)
        assertEquals("h264", content.codecName)
        assertArrayEquals(byteArrayOf(0x01, 0x64, 0x00), content.extradata)
        assertEquals(1, content.packets.size)
        assertEquals(500L, content.startPtsMicros)
    }

    @Test
    fun `replay snapshot accepts a missing extradata`() {
        val ring = ReplayPacketRing(windowNanos = 1_000_000_000L, maxBytes = 1_000)
        ring.add(byteArrayOf(7), 100L, keyframe = true)
        val encoded = ReplaySnapshot.encode(640, 360, "hevc", null, ring.snapshot()!!)!!
        val content = ReplaySnapshot.decode(encoded)!!
        assertNull(content.extradata)
    }
}
