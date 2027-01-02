package com.dreamdisplaysx.media.player.ffmpeg

import com.dreamdisplaysx.media.player.pipeline.FrameSurface
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

/**
 * Pure-JVM frame pacer for [FfmpegSession].
 *
 * Software H.264 decodes several times faster than real time while audio drains at 1.0x.
 * Without waiting until each frame approaches the active playback clock, [FrameSurface]'s
 * 4-slot display queue fills with far-future frames and continuously evicts the oldest
 * entry before `MAX_HEAD_WAIT_NS` can expire, freezing the picture while sound keeps playing.
 */
internal object FfmpegVideoPacer {

    /** Present frames slightly ahead of the master clock so the render thread picks them on time. */
    const val DEFAULT_LEAD_NS: Long = 40_000_000L

    /** Upper bound on a single pacing wait so a stalled clock cannot hang the decode thread. */
    const val MAX_WAIT_NS: Long = 1_500_000_000L

    /** Minimum buffered audio cushion before muxed video pacing yields to refill the audio line. */
    const val MUXED_AUDIO_FLOOR_NS: Long = 100_000_000L

    /** Offset threshold above which the stream PTS base is anchored to the playback clock. */
    const val PTS_ANCHOR_THRESHOLD_NS: Long = 5_000_000_000L

    private const val POLL_SLICE_NS: Long = 10_000_000L
    private const val SPIN_THRESHOLD_NS: Long = 300_000L

    /**
     * Computes the PTS offset needed to align a stream whose initial PTS differs sharply from
     * [clockNanos] (for example live streams or non-zero container start times).
     */
    fun initialPtsOffset(firstFramePtsNanos: Long, clockNanos: Long): Long {
        if (firstFramePtsNanos == FrameSurface.SHOW_NOW || clockNanos < 0L) return 0L
        val delta = firstFramePtsNanos - clockNanos
        return if (abs(delta) > PTS_ANCHOR_THRESHOLD_NS) delta else 0L
    }

    /**
     * Waits until [alignedPtsNanos] is within [leadNs] of [clockNanos].
     *
     * Returns `true` when the frame should be presented (including when behind the clock,
     * yielding to refill muxed audio, or hitting [maxWaitNs]), and `false` only when aborted
     * or interrupted.
     */
    fun awaitFrameSlot(
        alignedPtsNanos: Long,
        clockNanos: () -> Long,
        isAborted: () -> Boolean,
        shouldYieldForAudio: () -> Boolean = { false },
        leadNs: Long = DEFAULT_LEAD_NS,
        maxWaitNs: Long = MAX_WAIT_NS,
        nanoTime: () -> Long = System::nanoTime,
        park: (Long) -> Unit = LockSupport::parkNanos,
    ): Boolean {
        if (isAborted()) return false
        if (alignedPtsNanos == FrameSurface.SHOW_NOW) return true
        val due = alignedPtsNanos - leadNs
        val waitStart = nanoTime()
        while (true) {
            if (isAborted()) return false
            val nowClock = clockNanos()
            if (nowClock < 0L) return true
            val diff = due - nowClock
            if (diff <= 0L) return true
            if (shouldYieldForAudio()) return true
            if (nanoTime() - waitStart >= maxWaitNs) return true
            val slice = minOf(diff, POLL_SLICE_NS)
            if (slice > SPIN_THRESHOLD_NS) {
                park(slice)
                if (Thread.interrupted()) {
                    Thread.currentThread().interrupt()
                    return false
                }
            } else {
                Thread.onSpinWait()
            }
        }
    }
}
