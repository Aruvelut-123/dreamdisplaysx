package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean

internal class FfmpegAbortRegistryTest {

    @Test
    fun `registered token is positive 31-bit non-zero and tracks flag live`() {
        val flag = AtomicBoolean(false)
        val token = FfmpegAbortRegistry.register(flag)
        try {
            assertTrue(token > 0L, "token must be positive and non-zero, got $token")
            assertTrue(token <= Int.MAX_VALUE.toLong(), "token must fit in 31 bits, got $token")
            assertFalse(FfmpegAbortRegistry.isAborted(token))
            flag.set(true)
            assertTrue(FfmpegAbortRegistry.isAborted(token))
        } finally {
            FfmpegAbortRegistry.unregister(token)
        }
    }

    @Test
    fun `unregistered token reads as aborted and zero reads as not aborted`() {
        assertFalse(FfmpegAbortRegistry.isAborted(0L))
        val token = FfmpegAbortRegistry.register(AtomicBoolean(false))
        assertFalse(FfmpegAbortRegistry.isAborted(token))
        FfmpegAbortRegistry.unregister(token)
        assertTrue(FfmpegAbortRegistry.isAborted(token))
        // Repeated unregister is a safe no-op.
        FfmpegAbortRegistry.unregister(token)
        FfmpegAbortRegistry.unregister(0L)
    }

    @Test
    fun `concurrent tokens are isolated`() {
        val flagA = AtomicBoolean(false)
        val flagB = AtomicBoolean(false)
        val tokenA = FfmpegAbortRegistry.register(flagA)
        val tokenB = FfmpegAbortRegistry.register(flagB)
        try {
            assertNotEquals(tokenA, tokenB)
            flagA.set(true)
            assertTrue(FfmpegAbortRegistry.isAborted(tokenA))
            assertFalse(FfmpegAbortRegistry.isAborted(tokenB))
        } finally {
            FfmpegAbortRegistry.unregister(tokenA)
            FfmpegAbortRegistry.unregister(tokenB)
        }
    }
}
