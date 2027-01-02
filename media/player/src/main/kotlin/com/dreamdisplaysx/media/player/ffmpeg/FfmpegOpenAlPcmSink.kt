package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.util.log.DreamLog
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * OpenAL-backed [FfmpegPcmSink] for isolated Android JVMs (Zalith / Pojav / FCL)
 * where `android.media.AudioTrack` is absent from the classpath while Minecraft's
 * LWJGL OpenAL Soft (OpenSL ES) context is already running process-wide.
 *
 * Uses reflection exclusively so this class has zero compile-time LWJGL dependency
 * and can be unit-tested on any JVM via [OpenAlOps].
 */
internal class FfmpegOpenAlPcmSink(
    private val debugLabel: String,
    private val ops: OpenAlOps = ReflectiveOpenAlOps(),
) : FfmpegPcmSink {

    internal interface OpenAlOps {
        fun isAvailable(): Boolean
        fun hasCurrentContext(): Boolean
        fun getError(): Int
        fun genSource(): Int
        fun deleteSource(source: Int)
        fun isSource(source: Int): Boolean
        fun genBuffer(): Int
        fun deleteBuffer(buffer: Int)
        fun bufferData(buffer: Int, format: Int, data: ByteBuffer, sampleRate: Int)
        fun sourceQueueBuffer(source: Int, buffer: Int)
        fun sourceUnqueueBuffer(source: Int): Int
        fun sourcePlay(source: Int)
        fun sourceStop(source: Int)
        fun sourcei(source: Int, param: Int, value: Int)
        fun sourcef(source: Int, param: Int, value: Float)
        fun source3f(source: Int, param: Int, v1: Float, v2: Float, v3: Float)
        fun getSourcei(source: Int, param: Int): Int
    }

    private class ReflectiveOpenAlOps : OpenAlOps {
        private val bindings: Bindings? by lazy {
            runCatching {
                val al10 = Class.forName("org.lwjgl.openal.AL10")
                val alc10 = Class.forName("org.lwjgl.openal.ALC10")
                val intT = Int::class.javaPrimitiveType
                val floatT = Float::class.javaPrimitiveType
                Bindings(
                    alcGetCurrentContext = alc10.getMethod("alcGetCurrentContext"),
                    alGetError = al10.getMethod("alGetError"),
                    alGenSources = al10.getMethod("alGenSources"),
                    alDeleteSources = al10.getMethod("alDeleteSources", intT),
                    alIsSource = al10.getMethod("alIsSource", intT),
                    alGenBuffers = al10.getMethod("alGenBuffers"),
                    alDeleteBuffers = al10.getMethod("alDeleteBuffers", intT),
                    alBufferData = al10.getMethod("alBufferData", intT, intT, ByteBuffer::class.java, intT),
                    alSourceQueueBuffers = al10.getMethod("alSourceQueueBuffers", intT, intT),
                    alSourceUnqueueBuffers = al10.getMethod("alSourceUnqueueBuffers", intT),
                    alSourcePlay = al10.getMethod("alSourcePlay", intT),
                    alSourceStop = al10.getMethod("alSourceStop", intT),
                    alSourcei = al10.getMethod("alSourcei", intT, intT, intT),
                    alSourcef = al10.getMethod("alSourcef", intT, intT, floatT),
                    alSource3f = al10.getMethod("alSource3f", intT, intT, floatT, floatT, floatT),
                    alGetSourcei = al10.getMethod("alGetSourcei", intT, intT),
                )
            }.getOrNull()
        }

        private class Bindings(
            val alcGetCurrentContext: Method,
            val alGetError: Method,
            val alGenSources: Method,
            val alDeleteSources: Method,
            val alIsSource: Method,
            val alGenBuffers: Method,
            val alDeleteBuffers: Method,
            val alBufferData: Method,
            val alSourceQueueBuffers: Method,
            val alSourceUnqueueBuffers: Method,
            val alSourcePlay: Method,
            val alSourceStop: Method,
            val alSourcei: Method,
            val alSourcef: Method,
            val alSource3f: Method,
            val alGetSourcei: Method,
        )

        override fun isAvailable(): Boolean = bindings != null

        override fun hasCurrentContext(): Boolean {
            val b = bindings ?: return false
            return runCatching { ((b.alcGetCurrentContext.invoke(null) as? Long) ?: 0L) != 0L }.getOrDefault(false)
        }

        override fun getError(): Int = (bindings?.alGetError?.invoke(null) as? Int) ?: -1

        override fun genSource(): Int = (bindings!!.alGenSources.invoke(null) as Int)

        override fun deleteSource(source: Int) {
            bindings?.alDeleteSources?.invoke(null, source)
        }

        override fun isSource(source: Int): Boolean =
            runCatching { (bindings?.alIsSource?.invoke(null, source) as? Boolean) ?: false }.getOrDefault(false)

        override fun genBuffer(): Int = (bindings!!.alGenBuffers.invoke(null) as Int)

        override fun deleteBuffer(buffer: Int) {
            bindings?.alDeleteBuffers?.invoke(null, buffer)
        }

        override fun bufferData(buffer: Int, format: Int, data: ByteBuffer, sampleRate: Int) {
            bindings!!.alBufferData.invoke(null, buffer, format, data, sampleRate)
        }

        override fun sourceQueueBuffer(source: Int, buffer: Int) {
            bindings!!.alSourceQueueBuffers.invoke(null, source, buffer)
        }

        override fun sourceUnqueueBuffer(source: Int): Int =
            (bindings!!.alSourceUnqueueBuffers.invoke(null, source) as Int)

        override fun sourcePlay(source: Int) {
            bindings!!.alSourcePlay.invoke(null, source)
        }

        override fun sourceStop(source: Int) {
            bindings!!.alSourceStop.invoke(null, source)
        }

        override fun sourcei(source: Int, param: Int, value: Int) {
            bindings!!.alSourcei.invoke(null, source, param, value)
        }

        override fun sourcef(source: Int, param: Int, value: Float) {
            bindings!!.alSourcef.invoke(null, source, param, value)
        }

        override fun source3f(source: Int, param: Int, v1: Float, v2: Float, v3: Float) {
            bindings!!.alSource3f.invoke(null, source, param, v1, v2, v3)
        }

        override fun getSourcei(source: Int, param: Int): Int =
            (bindings!!.alGetSourcei.invoke(null, source, param) as Int)
    }

    private data class QueuedBuf(val id: Int, val bytes: Int)

    private val logger = DreamLog.of("FfmpegOpenAlAudio")
    private val alLock = Any()

    @Volatile
    private var opened = false

    @Volatile
    private var muted = false

    @Volatile
    private var written = 0L

    @Volatile
    private var lastReportedPlayedBytes = 0L

    private var source = 0
    private val allBufferIds = ArrayList<Int>(BUFFER_COUNT)
    private val freeBuffers = ArrayDeque<Int>(BUFFER_COUNT)
    private val queuedBuffers = ArrayDeque<QueuedBuf>(BUFFER_COUNT)
    private var queuedTotalBytes = 0L
    private var completedBytes = 0L
    private var uploadBuf: ByteBuffer? = null

    override val isOpen: Boolean get() = opened

    override fun open(): Boolean {
        if (opened) return true
        if (!ops.isAvailable()) {
            logger.warn("{} OpenAL (LWJGL) unavailable on this classpath; no audio", debugLabel)
            return false
        }
        if (!ops.hasCurrentContext()) {
            logger.warn("{} OpenAL has no active context; no audio", debugLabel)
            return false
        }
        return try {
            synchronized(alLock) {
                if (opened) return true
                ops.getError()
                val src = ops.genSource()
                val errSrc = ops.getError()
                if (src == 0 || errSrc != AL_NO_ERROR) {
                    if (src != 0) runCatching { ops.deleteSource(src) }
                    logger.warn("{} OpenAL alGenSources failed (err={})", debugLabel, errSrc)
                    return false
                }
                source = src
                // Keep the source listener-relative with zero rolloff so OpenAL never attenuates it
                // to silence when the player moves away from world origin (FfmpegAudioOutput already
                // applies distance attenuation and DSP gain to the PCM samples).
                ops.sourcei(src, AL_SOURCE_RELATIVE, AL_TRUE)
                ops.source3f(src, AL_POSITION, 0f, 0f, 0f)
                ops.sourcef(src, AL_ROLLOFF_FACTOR, 0f)
                ops.sourcef(src, AL_GAIN, if (muted) 0f else 1f)

                allBufferIds.clear()
                freeBuffers.clear()
                queuedBuffers.clear()
                repeat(BUFFER_COUNT) {
                    val buf = ops.genBuffer()
                    val errBuf = ops.getError()
                    if (buf == 0 || errBuf != AL_NO_ERROR) {
                        if (buf != 0) runCatching { ops.deleteBuffer(buf) }
                        cleanupLocked()
                        logger.warn("{} OpenAL alGenBuffers failed (err={})", debugLabel, errBuf)
                        return false
                    }
                    allBufferIds.add(buf)
                    freeBuffers.addLast(buf)
                }

                written = 0L
                completedBytes = 0L
                queuedTotalBytes = 0L
                lastReportedPlayedBytes = 0L
                opened = true
            }
            logger.info("{} OpenAL PCM sink opened: {} Hz/{}ch, {} buffers", debugLabel, SAMPLE_RATE, CHANNELS, BUFFER_COUNT)
            true
        } catch (t: Throwable) {
            logger.warn("{} OpenAL sink open failed ({}), continuing without sound", debugLabel, t.message)
            close()
            false
        }
    }

    override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
        if (!opened) return -1
        if (length <= 0) return 0
        if (offset < 0 || offset + length > pcm.size) return -1
        val alignedLen = length / BYTES_PER_FRAME * BYTES_PER_FRAME
        if (alignedLen <= 0) return 0

        return try {
            synchronized(alLock) {
                val src = source
                if (!opened || src == 0 || !ops.hasCurrentContext() || !ops.isSource(src)) {
                    opened = false
                    return -1
                }
                reclaimProcessedLocked(src)
                val bufId = freeBuffers.removeFirstOrNull() ?: return 0

                var direct = uploadBuf
                if (direct == null || direct.capacity() < alignedLen) {
                    direct = ByteBuffer.allocateDirect(alignedLen).order(ByteOrder.nativeOrder())
                    uploadBuf = direct
                }
                direct.clear()
                direct.put(pcm, offset, alignedLen)
                direct.flip()

                ops.bufferData(bufId, AL_FORMAT_STEREO16, direct, SAMPLE_RATE)
                ops.sourceQueueBuffer(src, bufId)
                queuedBuffers.addLast(QueuedBuf(bufId, alignedLen))
                queuedTotalBytes += alignedLen
                written += alignedLen

                if (ops.getSourcei(src, AL_SOURCE_STATE) != AL_PLAYING) {
                    ops.sourcePlay(src)
                }
                alignedLen
            }
        } catch (t: Throwable) {
            logger.warn("{} OpenAL write failed: {}", debugLabel, t.message)
            opened = false
            -1
        }
    }

    override val writtenBytes: Long get() = written

    override val playedBytes: Long
        get() {
            synchronized(alLock) {
                val src = source
                if (!opened || src == 0 || !ops.hasCurrentContext() || !ops.isSource(src)) {
                    return lastReportedPlayedBytes
                }
                return runCatching {
                    reclaimProcessedLocked(src)
                    val inFlight = ops.getSourcei(src, AL_BYTE_OFFSET)
                        .coerceAtLeast(0)
                        .toLong()
                        .coerceAtMost(queuedTotalBytes)
                    val total = (completedBytes + inFlight).coerceIn(lastReportedPlayedBytes, written)
                    lastReportedPlayedBytes = total
                    total
                }.getOrDefault(lastReportedPlayedBytes)
            }
        }

    override fun flush() {
        synchronized(alLock) {
            val src = source
            if (!opened || src == 0 || !ops.hasCurrentContext() || !ops.isSource(src)) return
            runCatching {
                ops.sourceStop(src)
                val queued = ops.getSourcei(src, AL_BUFFERS_QUEUED)
                repeat(queued.coerceAtLeast(0)) {
                    ops.sourceUnqueueBuffer(src)
                }
            }.onFailure { logger.warn("{} OpenAL flush failed: {}", debugLabel, it.message) }
            queuedBuffers.clear()
            freeBuffers.clear()
            for (id in allBufferIds) freeBuffers.addLast(id)
            queuedTotalBytes = 0L
            written = 0L
            completedBytes = 0L
            lastReportedPlayedBytes = 0L
        }
    }

    override fun setVolume(volume: Double) {
        val isMuted = volume <= 0.0
        muted = isMuted
        synchronized(alLock) {
            val src = source
            if (!opened || src == 0 || !ops.hasCurrentContext() || !ops.isSource(src)) return
            // FfmpegAudioOutput already applies the continuous 0..2 gain to the PCM samples,
            // so AL_GAIN is strictly binary mute/unmute to avoid double attenuation.
            runCatching { ops.sourcef(src, AL_GAIN, if (isMuted) 0f else 1f) }
        }
    }

    override fun close() {
        opened = false
        synchronized(alLock) {
            cleanupLocked()
        }
    }

    private fun reclaimProcessedLocked(src: Int) {
        val processed = ops.getSourcei(src, AL_BUFFERS_PROCESSED)
        repeat(processed.coerceAtLeast(0)) {
            val bufId = ops.sourceUnqueueBuffer(src)
            if (bufId <= 0) return
            val head = queuedBuffers.firstOrNull()
            if (head != null && head.id == bufId) {
                queuedBuffers.removeFirst()
                completedBytes += head.bytes
                queuedTotalBytes = (queuedTotalBytes - head.bytes).coerceAtLeast(0L)
            } else {
                val idx = queuedBuffers.indexOfFirst { it.id == bufId }
                if (idx >= 0) {
                    val removed = queuedBuffers.removeAt(idx)
                    completedBytes += removed.bytes
                    queuedTotalBytes = (queuedTotalBytes - removed.bytes).coerceAtLeast(0L)
                }
            }
            freeBuffers.addLast(bufId)
        }
    }

    private fun cleanupLocked() {
        val src = source
        source = 0
        val bufs = allBufferIds.toList()
        allBufferIds.clear()
        freeBuffers.clear()
        queuedBuffers.clear()
        queuedTotalBytes = 0L
        written = 0L
        completedBytes = 0L
        lastReportedPlayedBytes = 0L
        uploadBuf = null

        if ((src != 0 || bufs.isNotEmpty()) && ops.hasCurrentContext()) {
            if (src != 0 && ops.isSource(src)) {
                runCatching {
                    ops.sourceStop(src)
                    val queued = ops.getSourcei(src, AL_BUFFERS_QUEUED)
                    repeat(queued.coerceAtLeast(0)) { ops.sourceUnqueueBuffer(src) }
                }
                runCatching { ops.deleteSource(src) }
            }
            for (buf in bufs) {
                runCatching { ops.deleteBuffer(buf) }
            }
        }
    }

    companion object {
        const val AL_NO_ERROR = 0
        const val AL_TRUE = 1
        const val AL_SOURCE_RELATIVE = 0x202
        const val AL_POSITION = 0x1004
        const val AL_GAIN = 0x100A
        const val AL_SOURCE_STATE = 0x1010
        const val AL_PLAYING = 0x1012
        const val AL_BUFFERS_QUEUED = 0x1015
        const val AL_BUFFERS_PROCESSED = 0x1016
        const val AL_ROLLOFF_FACTOR = 0x1021
        const val AL_FORMAT_STEREO16 = 0x1103
        const val AL_BYTE_OFFSET = 0x1026
        const val BUFFER_COUNT = 16

        private const val SAMPLE_RATE = FfmpegAudioDecoder.TARGET_RATE
        private const val CHANNELS = FfmpegAudioDecoder.TARGET_CHANNELS
        private const val BYTES_PER_FRAME = CHANNELS * 2
    }
}
