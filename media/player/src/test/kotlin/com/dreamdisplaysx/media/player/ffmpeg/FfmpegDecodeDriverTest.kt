package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FfmpegDecodeDriverTest {
    private val eagain = -11
    private val eof = -541478725

    @Test
    fun `retries sendPacket after draining frames when send returns EAGAIN`() {
        var sendAttempts = 0
        var framesDelivered = 0
        var receiveCalls = 0
        var sleeps = 0

        val outcome = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = {
                sendAttempts++
                if (sendAttempts <= 2) eagain else FfmpegDecodeDriver.RC_OK
            },
            receiveFrame = {
                receiveCalls++
                // Deliver one frame on each of the two EAGAIN retries, then drain one more after send succeeds.
                if (receiveCalls <= 3) FfmpegDecodeDriver.RC_OK else eagain
            },
            onFrame = {
                framesDelivered++
                true
            },
            onBothEagain = {
                sleeps++
                true
            },
        )

        assertEquals(FfmpegDecodeDriver.Outcome.CONTINUE, outcome)
        assertEquals(3, sendAttempts, "packet must be retried until accepted, never dropped")
        assertEquals(3, framesDelivered)
        assertEquals(0, sleeps)
    }

    @Test
    fun `drains all queued output frames after packet is accepted`() {
        var remaining = 4
        var delivered = 0

        val outcome = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = { FfmpegDecodeDriver.RC_OK },
            receiveFrame = {
                if (remaining > 0) {
                    remaining--
                    FfmpegDecodeDriver.RC_OK
                } else {
                    eagain
                }
            },
            onFrame = {
                delivered++
                true
            },
        )

        assertEquals(FfmpegDecodeDriver.Outcome.CONTINUE, outcome)
        assertEquals(4, delivered)
    }

    @Test
    fun `flush drains tail frames until EOF`() {
        var remaining = 3
        var delivered = 0
        var sendCalls = 0

        val outcome = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            isFlush = true,
            sendPacket = {
                sendCalls++
                FfmpegDecodeDriver.RC_OK
            },
            receiveFrame = {
                if (remaining > 0) {
                    remaining--
                    FfmpegDecodeDriver.RC_OK
                } else {
                    eagain
                }
            },
            onFrame = {
                delivered++
                true
            },
        )

        assertEquals(FfmpegDecodeDriver.Outcome.EOF, outcome)
        assertEquals(1, sendCalls)
        assertEquals(3, delivered)
    }

    @Test
    fun `abort during drain exits promptly with CONTINUE`() {
        var delivered = 0
        var aborted = false

        val outcome = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            isAborted = { aborted },
            sendPacket = { FfmpegDecodeDriver.RC_OK },
            receiveFrame = { FfmpegDecodeDriver.RC_OK },
            onFrame = {
                delivered++
                if (delivered == 2) aborted = true
                true
            },
        )

        assertEquals(FfmpegDecodeDriver.Outcome.CONTINUE, outcome)
        assertEquals(2, delivered)
    }

    @Test
    fun `stuck EAGAIN loop hits MAX_CYCLES_PER_PACKET and reports send error`() {
        var sendCalls = 0
        var reportedErr = 0

        val outcome = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = {
                sendCalls++
                eagain
            },
            receiveFrame = { eagain },
            onFrame = { true },
            onSendError = { reportedErr = it },
            onBothEagain = { true },
        )

        assertEquals(FfmpegDecodeDriver.Outcome.ERROR, outcome)
        assertEquals(FfmpegDecodeDriver.MAX_CYCLES_PER_PACKET, sendCalls)
        assertEquals(eagain, reportedErr)
    }

    @Test
    fun `send error receive error and frame consumer failure all return ERROR`() {
        var sendErr = 0
        val outSend = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = { -22 },
            receiveFrame = { eagain },
            onFrame = { true },
            onSendError = { sendErr = it },
        )
        assertEquals(FfmpegDecodeDriver.Outcome.ERROR, outSend)
        assertEquals(-22, sendErr)

        var recvErr = 0
        val outRecv = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = { FfmpegDecodeDriver.RC_OK },
            receiveFrame = { -5 },
            onFrame = { true },
            onReceiveError = { recvErr = it },
        )
        assertEquals(FfmpegDecodeDriver.Outcome.ERROR, outRecv)
        assertEquals(-5, recvErr)

        var frameCalled = false
        val outFrame = FfmpegDecodeDriver.feedAndDrain(
            eagain = eagain,
            eof = eof,
            sendPacket = { FfmpegDecodeDriver.RC_OK },
            receiveFrame = { FfmpegDecodeDriver.RC_OK },
            onFrame = {
                frameCalled = true
                false
            },
        )
        assertTrue(frameCalled)
        assertEquals(FfmpegDecodeDriver.Outcome.ERROR, outFrame)
    }
}
