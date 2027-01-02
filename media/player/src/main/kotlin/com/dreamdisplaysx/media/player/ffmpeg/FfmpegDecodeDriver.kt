package com.dreamdisplaysx.media.player.ffmpeg

/**
 * Pure-JVM send/receive state machine for FFmpeg's decoupled decode API
 * (`avcodec_send_packet` / `avcodec_receive_frame`).
 *
 * Asynchronous hardware decoders such as Android `h264_mediacodec` frequently return
 * `AVERROR(EAGAIN)` from `avcodec_send_packet` while decoded frames wait in the output
 * queue. Ignoring `EAGAIN` silently drops compressed packets, corrupting reference chains
 * (smearing, macroblock distortion, and stalls until the next IDR keyframe).
 *
 * This driver retries `sendPacket` after draining available output frames whenever
 * `sendPacket` returns [eagain], and drains every queued output frame once accepted.
 */
internal object FfmpegDecodeDriver {
    /** Return code meaning success in FFmpeg APIs. */
    const val RC_OK: Int = 0

    /** Safety bound preventing an infinite loop if a broken decoder stalls on both queues. */
    const val MAX_CYCLES_PER_PACKET: Int = 256

    /** Terminal outcome of a [feedAndDrain] call. */
    enum class Outcome {
        /** Packet accepted (or aborted) and all immediately available frames drained. */
        CONTINUE,

        /** Decoder reached end of stream. */
        EOF,

        /** Unrecoverable send, receive, or frame-conversion error occurred. */
        ERROR,
    }

    /**
     * Feeds one packet (or flush signal when [isFlush] is true) and drains all ready output frames.
     *
     * @param eagain platform value of `AVERROR(EAGAIN)`
     * @param eof platform value of `AVERROR_EOF`
     * @param isFlush true when draining tail frames after sending `null` at demuxer EOF
     * @param isAborted checked between iterations so shutdown cancels promptly
     * @param sendPacket invokes `avcodec_send_packet`
     * @param receiveFrame invokes `avcodec_receive_frame`
     * @param onFrame consumes one frame after `receiveFrame` returns [RC_OK]; return `false` to abort with [Outcome.ERROR]
     * @param onSendError invoked when `sendPacket` fails or exceeds [MAX_CYCLES_PER_PACKET]
     * @param onReceiveError invoked when `receiveFrame` fails with an unexpected code
     * @param onBothEagain pause hook when both send and receive report [eagain]; return `false` to stop waiting
     */
    inline fun feedAndDrain(
        eagain: Int,
        eof: Int,
        isFlush: Boolean = false,
        isAborted: () -> Boolean = { false },
        sendPacket: () -> Int,
        receiveFrame: () -> Int,
        onFrame: () -> Boolean,
        onSendError: (Int) -> Unit = {},
        onReceiveError: (Int) -> Unit = {},
        onBothEagain: () -> Boolean = { defaultSleep() },
    ): Outcome {
        var sent = false
        var cycles = 0
        while (!sent) {
            if (isAborted()) return Outcome.CONTINUE
            if (++cycles > MAX_CYCLES_PER_PACKET) {
                onSendError(eagain)
                return Outcome.ERROR
            }
            val src = sendPacket()
            when {
                src == RC_OK || src == eof -> sent = true
                src == eagain -> {
                    when (val rrc = receiveFrame()) {
                        RC_OK -> if (!onFrame()) return Outcome.ERROR
                        eof -> return Outcome.EOF
                        eagain -> if (!onBothEagain()) return Outcome.CONTINUE
                        else -> {
                            onReceiveError(rrc)
                            return Outcome.ERROR
                        }
                    }
                }
                else -> {
                    onSendError(src)
                    return Outcome.ERROR
                }
            }
        }

        var drained = 0
        while (drained < MAX_CYCLES_PER_PACKET) {
            if (isAborted()) return Outcome.CONTINUE
            val rrc = receiveFrame()
            when {
                rrc == RC_OK -> {
                    drained++
                    if (!onFrame()) return Outcome.ERROR
                }
                rrc == eagain -> return if (isFlush) Outcome.EOF else Outcome.CONTINUE
                rrc == eof -> return Outcome.EOF
                else -> {
                    onReceiveError(rrc)
                    return Outcome.ERROR
                }
            }
        }
        return Outcome.CONTINUE
    }

    /** Sleeps briefly when both decoder input and output queues report `EAGAIN`. */
    fun defaultSleep(): Boolean = try {
        Thread.sleep(1L)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}
