package com.dreamdisplaysx.media.player.ffmpeg

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM registry mapping compact 31-bit tokens to per-demuxer abort flags.
 *
 * JavaCPP exposes only 10 static trampoline slots for `AVIOInterruptCB.Callback_Pointer`,
 * so `FfmpegDemuxer` installs a single shared callback and passes a token from this
 * registry through `opaque`. Keeping tokens strictly in `1..Int.MAX_VALUE` guarantees
 * lossless round-trips through `void*` on both 32-bit (`windows-x86`) and 64-bit targets
 * without colliding with NULL.
 */
internal object FfmpegAbortRegistry {

    private val nextToken = AtomicInteger(0)
    private val flags = ConcurrentHashMap<Long, AtomicBoolean>()

    /** Registers [flag] and returns a positive non-zero 31-bit token. */
    fun register(flag: AtomicBoolean): Long {
        while (true) {
            val candidate = (nextToken.incrementAndGet() and 0x7FFF_FFFF)
            if (candidate == 0) continue
            val token = candidate.toLong()
            if (flags.putIfAbsent(token, flag) == null) return token
        }
    }

    /** Removes [token] from the registry; `0L` is a no-op. */
    fun unregister(token: Long) {
        if (token != 0L) {
            flags.remove(token)
        }
    }

    /**
     * Returns whether [token] has been aborted.
     *
     * Token `0L` (no token assigned) reports `false`; any non-zero token that is no
     * longer registered safely reports `true` so a late callback never hangs after close.
     */
    fun isAborted(token: Long): Boolean {
        if (token == 0L) return false
        val flag = flags[token] ?: return true
        return flag.get()
    }
}
