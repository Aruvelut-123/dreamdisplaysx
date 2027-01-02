package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class FfmpegOpenAlPcmSinkTest {

    private class FakeOpenAlOps(
        var available: Boolean = true,
        var contextActive: Boolean = true,
    ) : FfmpegOpenAlPcmSink.OpenAlOps {
        private var nextSourceId = 1
        private var nextBufferId = 100
        val aliveSources = LinkedHashSet<Int>()
        val aliveBuffers = LinkedHashSet<Int>()
        val deletedSources = ArrayList<Int>()
        val deletedBuffers = ArrayList<Int>()
        val intParams = HashMap<Pair<Int, Int>, Int>()
        val floatParams = HashMap<Pair<Int, Int>, Float>()
        val vec3Params = HashMap<Pair<Int, Int>, Triple<Float, Float, Float>>()
        val queued = ArrayDeque<Int>()
        var processedCount = 0
        var playing = false
        var playCalls = 0
        var stopCalls = 0
        var byteOffset = 0
        var lastBufferDirect = false
        var lastBufferSize = 0
        var lastSampleRate = 0

        override fun isAvailable(): Boolean = available
        override fun hasCurrentContext(): Boolean = contextActive
        override fun getError(): Int = FfmpegOpenAlPcmSink.AL_NO_ERROR

        override fun genSource(): Int {
            val id = nextSourceId++
            aliveSources.add(id)
            return id
        }

        override fun deleteSource(source: Int) {
            if (aliveSources.remove(source)) deletedSources.add(source)
        }

        override fun isSource(source: Int): Boolean = source in aliveSources

        override fun genBuffer(): Int {
            val id = nextBufferId++
            aliveBuffers.add(id)
            return id
        }

        override fun deleteBuffer(buffer: Int) {
            if (aliveBuffers.remove(buffer)) deletedBuffers.add(buffer)
        }

        override fun bufferData(buffer: Int, format: Int, data: ByteBuffer, sampleRate: Int) {
            assertEquals(FfmpegOpenAlPcmSink.AL_FORMAT_STEREO16, format)
            lastBufferDirect = data.isDirect
            lastBufferSize = data.remaining()
            lastSampleRate = sampleRate
        }

        override fun sourceQueueBuffer(source: Int, buffer: Int) {
            queued.addLast(buffer)
        }

        override fun sourceUnqueueBuffer(source: Int): Int {
            if (processedCount > 0) processedCount--
            return queued.removeFirst()
        }

        override fun sourcePlay(source: Int) {
            playing = true
            playCalls++
        }

        override fun sourceStop(source: Int) {
            playing = false
            stopCalls++
            processedCount = 0
        }

        override fun sourcei(source: Int, param: Int, value: Int) {
            intParams[source to param] = value
        }

        override fun sourcef(source: Int, param: Int, value: Float) {
            floatParams[source to param] = value
        }

        override fun source3f(source: Int, param: Int, v1: Float, v2: Float, v3: Float) {
            vec3Params[source to param] = Triple(v1, v2, v3)
        }

        override fun getSourcei(source: Int, param: Int): Int = when (param) {
            FfmpegOpenAlPcmSink.AL_SOURCE_STATE -> if (playing) FfmpegOpenAlPcmSink.AL_PLAYING else 0
            FfmpegOpenAlPcmSink.AL_BUFFERS_QUEUED -> queued.size
            FfmpegOpenAlPcmSink.AL_BUFFERS_PROCESSED -> processedCount
            FfmpegOpenAlPcmSink.AL_BYTE_OFFSET -> byteOffset
            else -> 0
        }
    }

    @Test
    fun `open fails cleanly without OpenAL context and configures listener-relative source when active`() {
        val noCtx = FakeOpenAlOps(contextActive = false)
        val failSink = FfmpegOpenAlPcmSink("test", noCtx)
        assertFalse(failSink.open())
        assertFalse(failSink.isOpen)

        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())
        assertTrue(sink.isOpen)
        assertEquals(1, ops.aliveSources.size)
        assertEquals(FfmpegOpenAlPcmSink.BUFFER_COUNT, ops.aliveBuffers.size)
        val src = ops.aliveSources.first()
        assertEquals(FfmpegOpenAlPcmSink.AL_TRUE, ops.intParams[src to FfmpegOpenAlPcmSink.AL_SOURCE_RELATIVE])
        assertEquals(Triple(0f, 0f, 0f), ops.vec3Params[src to FfmpegOpenAlPcmSink.AL_POSITION])
        assertEquals(0f, ops.floatParams[src to FfmpegOpenAlPcmSink.AL_ROLLOFF_FACTOR])
        assertEquals(1f, ops.floatParams[src to FfmpegOpenAlPcmSink.AL_GAIN])
        sink.close()
    }

    @Test
    fun `write uses direct aligned buffer, plays after underrun, caps queue at BUFFER_COUNT, and reclaims processed`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())

        val chunk = ByteArray(102) // 102 bytes -> aligned to 100 bytes (25 stereo S16 frames)
        assertEquals(100, sink.write(chunk, 0, chunk.size))
        assertTrue(ops.lastBufferDirect)
        assertEquals(100, ops.lastBufferSize)
        assertEquals(FfmpegAudioDecoder.TARGET_RATE, ops.lastSampleRate)
        assertEquals(1, ops.playCalls)

        // Simulate underrun before second write.
        ops.playing = false
        assertEquals(100, sink.write(chunk, 0, 100))
        assertEquals(2, ops.playCalls)

        repeat(FfmpegOpenAlPcmSink.BUFFER_COUNT - 2) {
            assertEquals(100, sink.write(chunk, 0, 100))
        }
        assertEquals(0, sink.write(chunk, 0, 100))

        ops.processedCount = 1
        assertEquals(100, sink.write(chunk, 0, 100))
        assertEquals((FfmpegOpenAlPcmSink.BUFFER_COUNT + 1) * 100L, sink.writtenBytes)
        sink.close()
    }

    @Test
    fun `playedBytes combines completed and in-flight offset monotonically and clamps to writtenBytes`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())

        val chunk = ByteArray(400)
        assertEquals(400, sink.write(chunk, 0, 400))
        assertEquals(400, sink.write(chunk, 0, 400))

        ops.byteOffset = 120
        assertEquals(120L, sink.playedBytes)

        // Reclaiming first buffer adds 400 bytes completed.
        ops.processedCount = 1
        ops.byteOffset = 80
        assertEquals(480L, sink.playedBytes)

        // Even if driver briefly reports smaller offset, playedBytes stays monotonic.
        ops.byteOffset = 20
        assertEquals(480L, sink.playedBytes)

        // Never exceeds writtenBytes.
        ops.byteOffset = 9999
        assertEquals(800L, sink.playedBytes)
        sink.close()
    }

    @Test
    fun `setVolume uses binary mute on OpenAL gain without double attenuation`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())
        val src = ops.aliveSources.first()

        sink.setVolume(0.0)
        assertEquals(0f, ops.floatParams[src to FfmpegOpenAlPcmSink.AL_GAIN])

        sink.setVolume(0.25)
        assertEquals(1f, ops.floatParams[src to FfmpegOpenAlPcmSink.AL_GAIN])

        sink.setVolume(1.8)
        assertEquals(1f, ops.floatParams[src to FfmpegOpenAlPcmSink.AL_GAIN])
        sink.close()
    }

    @Test
    fun `flush stops source, unqueues buffers, and resets counters`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())

        val chunk = ByteArray(400)
        assertEquals(400, sink.write(chunk, 0, 400))
        assertEquals(400, sink.write(chunk, 0, 400))
        ops.byteOffset = 160
        assertEquals(160L, sink.playedBytes)

        sink.flush()
        assertEquals(1, ops.stopCalls)
        assertEquals(0, ops.queued.size)
        assertEquals(0L, sink.writtenBytes)
        assertEquals(0L, sink.playedBytes)

        // All BUFFER_COUNT buffers are reusable again.
        repeat(FfmpegOpenAlPcmSink.BUFFER_COUNT) {
            assertEquals(400, sink.write(chunk, 0, 400))
        }
        sink.close()
    }

    @Test
    fun `write returns -1 gracefully when OpenAL context disappears`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())

        ops.contextActive = false
        assertEquals(-1, sink.write(ByteArray(400), 0, 400))
        assertFalse(sink.isOpen)
        sink.close()
    }

    @Test
    fun `close deletes source and all buffers and is idempotent`() {
        val ops = FakeOpenAlOps()
        val sink = FfmpegOpenAlPcmSink("test", ops)
        assertTrue(sink.open())

        sink.close()
        sink.close()
        assertEquals(1, ops.deletedSources.size)
        assertEquals(FfmpegOpenAlPcmSink.BUFFER_COUNT, ops.deletedBuffers.size)
        assertTrue(ops.aliveSources.isEmpty())
        assertTrue(ops.aliveBuffers.isEmpty())
    }
}
