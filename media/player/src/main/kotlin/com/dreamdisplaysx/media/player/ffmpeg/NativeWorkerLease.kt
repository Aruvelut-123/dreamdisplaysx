package com.dreamdisplaysx.media.player.ffmpeg

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates safe teardown of a worker thread that owns native FFmpeg resources.
 *
 * A control thread must never free native contexts after a timed-out `join()` while the
 * worker is still inside C code (`av_read_frame`, `avcodec_send_packet`, etc.): that
 * causes a use-after-free crash once the blocked syscall eventually unwinds. Instead,
 * [stopAndClose] signals abort and joins up to `joinTimeoutMs`; if the worker is still
 * alive, resource cleanup is deferred to [onWorkerExit] so exactly one thread closes the
 * resources strictly after the worker has finished touching them.
 */
internal class NativeWorkerLease(
    val name: String,
    private val onAbort: () -> Unit,
    private val closeResources: () -> Unit,
) {
    private val stopFlag = AtomicBoolean(false)
    private val ownerExited = AtomicBoolean(false)
    private val closeRequested = AtomicBoolean(false)
    private val closeClaimed = AtomicBoolean(false)

    @Volatile
    private var thread: Thread? = null

    /** True once stop/abort has been requested for this worker. */
    val isStopRequested: Boolean get() = stopFlag.get()

    /** True once the attached worker has exited (or no worker was attached before close). */
    val hasWorkerExited: Boolean get() = ownerExited.get()

    /** Records the worker thread governed by this lease. */
    fun attachThread(worker: Thread) {
        thread = worker
    }

    /**
     * Non-blocking abort signal: sets stop flag, triggers [onAbort], and interrupts the
     * worker thread. Never joins or frees native resources.
     */
    fun signalStop() {
        stopFlag.set(true)
        runCatching { onAbort() }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
        }
    }

    /**
     * Requests stop and closes native resources only if the worker has exited.
     *
     * @return `true` if the worker had exited and teardown completed (or was already
     *   claimed); `false` if the worker is still alive and cleanup was deferred to
     *   [onWorkerExit].
     */
    fun stopAndClose(waitForThread: Boolean, joinTimeoutMs: Long): Boolean {
        closeRequested.set(true)
        signalStop()
        val t = thread
        if (t == null) {
            ownerExited.set(true)
        } else if (waitForThread && t !== Thread.currentThread()) {
            runCatching { t.join(joinTimeoutMs) }
        }
        if (ownerExited.get()) {
            if (closeClaimed.compareAndSet(false, true)) {
                runCatching { closeResources() }
            }
            return true
        }
        return false
    }

    /**
     * Stops the worker without calling [onAbort] so a caller can take exclusive ownership
     * of still-open native resources (e.g. promoting a warmed-up quality channel).
     *
     * If the worker does not exit within [joinTimeoutMs], aborts and schedules deferred
     * close instead, returning `false`.
     */
    fun tryTransferOwnership(joinTimeoutMs: Long): Boolean {
        stopFlag.set(true)
        val t = thread
        if (t == null) {
            ownerExited.set(true)
        } else if (t !== Thread.currentThread()) {
            runCatching { t.join(joinTimeoutMs) }
        }
        if (ownerExited.get() && closeClaimed.compareAndSet(false, true)) {
            return true
        }
        closeRequested.set(true)
        signalStop()
        if (ownerExited.get() && closeClaimed.compareAndSet(false, true)) {
            runCatching { closeResources() }
        }
        return false
    }

    /**
     * Must be invoked from the worker thread's `finally` block.
     *
     * If a caller already requested close while this worker was still running, runs
     * [closeResources] exactly once before the thread terminates.
     */
    fun onWorkerExit() {
        ownerExited.set(true)
        if (closeRequested.get() && closeClaimed.compareAndSet(false, true)) {
            runCatching { closeResources() }
        }
    }
}
