package com.dreamdisplaysx.media.player.ffmpeg

/**
 * Rolling buffer of decoded stereo S16LE PCM, capped by content duration.
 *
 * ## What it is for
 *
 * When a local display is softly unloaded, [FfmpegSession.captureAudioPcm]
 * grabs the last few hundred milliseconds of *decoded* audio and stores it with
 * the video packet snapshot. On reappearance the replay video starts at the
 * captured keyframe and the captured PCM plays underneath it, so the user
 * hears the same second they were looking at instead of silence until the live
 * stream catches up.
 *
 * ## Unit and alignment
 *
 * Everything is in 44.1 kHz stereo S16LE — the single output shape every
 * [FfmpegPcmSink] and [FfmpegAudioOutput] is written for. A frame is 4 bytes.
 * The buffer is always kept frame-aligned at both ends, so a replayed slice
 * never starts mid-sample.
 *
 * ## Why copy-on-append instead of a true ring
 *
 * The retained duration is small (at most a few seconds — a few hundred KiB),
 * while appends happen once per decoded chunk (a few KiB). Shifting the valid
 * window with one `System.arraycopy` per append is simpler to reason about than
 * modular indexing and costs nanoseconds relative to audio decoding. It also
 * makes [tail] a single contiguous array copy with no wrap handling.
 *
 * ## Threading
 *
 * [append] runs on the audio decode thread; [tail] runs on the client thread
 * during unload. A small `synchronized` lock guards both.
 *
 * @param capacityNanos maximum retained duration in nanoseconds
 * @param sampleRate output sample rate (fixed by the pipeline)
 * @param channels output channel count (fixed by the pipeline)
 */
internal class PcmRingBuffer(
    private val capacityNanos: Long,
    private val sampleRate: Int = FfmpegAudioDecoder.TARGET_RATE,
    private val channels: Int = FfmpegAudioDecoder.TARGET_CHANNELS,
) {
    private companion object {
        const val BYTES_PER_SAMPLE = 2
    }

    private val bytesPerFrame: Int = channels * BYTES_PER_SAMPLE

    /** Capacity rounded down to a whole number of frames. */
    private val capacityBytes: Int = run {
        val frames = (capacityNanos.coerceAtLeast(0L) * sampleRate / 1_000_000_000L)
        (frames * bytesPerFrame).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong() / 4L).toInt()
    }

    /** Valid bytes, always beginning at index 0. Guarded by the object monitor. */
    private var data: ByteArray = ByteArray(0)

    /** Number of valid bytes in [data]. Guarded by the object monitor. */
    private var size: Int = 0

    /** Whether anything has been appended since [clear]. */
    @Volatile
    var hasData: Boolean = false
        private set

    /**
     * Appends one block of PCM. A trailing partial frame is trimmed so the buffer
     * always ends on a frame boundary.
     */
    fun append(pcm: ByteArray, length: Int = pcm.size) {
        val usable = (minOf(length, pcm.size) / bytesPerFrame) * bytesPerFrame
        if (usable <= 0 || capacityBytes <= 0) return
        synchronized(this) {
            if (usable >= capacityBytes) {
                // The new block alone fills or overflows the buffer: keep only its tail.
                ensureStorage(capacityBytes)
                System.arraycopy(pcm, usable - capacityBytes, data, 0, capacityBytes)
                size = capacityBytes
                hasData = true
                return
            }
            val combined = size + usable
            if (combined > capacityBytes) {
                // Drop the oldest bytes so the retained tail plus the new block fits.
                // Both ends are frame-aligned, so the cut is a whole number of frames.
                val dropBytes = combined - capacityBytes
                val keep = size - dropBytes
                if (keep > 0) System.arraycopy(data, dropBytes, data, 0, keep)
                size = keep
            }
            ensureStorage(size + usable)
            System.arraycopy(pcm, 0, data, size, usable)
            size += usable
            hasData = size > 0
        }
    }

    /** Grows the backing array geometrically up to [capacityBytes]; never shrinks. */
    private fun ensureStorage(needed: Int) {
        if (data.size >= needed) return
        val target = minOf(capacityBytes, maxOf(needed, if (data.isEmpty()) needed else data.size * 2))
        data = data.copyOf(target)
    }

    /**
     * Returns the most recent [maxNanos] of PCM in content order.
     *
     * @return a fresh frame-aligned array, or `null` when the buffer is empty or
     *   [maxNanos] is non-positive
     */
    fun tail(maxNanos: Long): ByteArray? {
        if (maxNanos <= 0L) return null
        val wantFrames = maxNanos * sampleRate / 1_000_000_000L
        if (wantFrames <= 0L) return null
        val wantBytes = (wantFrames * bytesPerFrame).coerceAtMost(Int.MAX_VALUE.toLong() - bytesPerFrame).toInt()
        if (wantBytes < bytesPerFrame) return null
        synchronized(this) {
            if (size <= 0) return null
            // Both size and wantBytes are frame-aligned, so `start` is too.
            val take = minOf(size, wantBytes)
            val start = size - take
            return data.copyOfRange(start, size)
        }
    }

    /** Discards everything (stop / teardown). */
    fun clear() {
        synchronized(this) {
            size = 0
            hasData = false
        }
    }
}
