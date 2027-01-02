package com.dreamdisplaysx.media.player.ffmpeg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class NativeWorkerLeaseTest {

    @Test
    fun `normal stop joins worker and closes resources once after worker finishes`() {
        val started = CountDownLatch(1)
        val workerActive = AtomicBoolean(false)
        val closedWhileActive = AtomicBoolean(false)
        val abortCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        lateinit var lease: NativeWorkerLease

        lease = NativeWorkerLease(
            name = "normal-stop",
            onAbort = { abortCount.incrementAndGet() },
            closeResources = {
                if (workerActive.get()) closedWhileActive.set(true)
                closeCount.incrementAndGet()
            },
        )

        val worker = Thread {
            workerActive.set(true)
            started.countDown()
            try {
                while (!lease.isStopRequested) {
                    Thread.sleep(5L)
                }
            } catch (_: InterruptedException) {
                // Expected abort wake-up.
            } finally {
                workerActive.set(false)
                lease.onWorkerExit()
            }
        }
        lease.attachThread(worker)
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))

        assertTrue(lease.stopAndClose(waitForThread = true, joinTimeoutMs = 2_000L))
        assertTrue(lease.hasWorkerExited)
        assertFalse(closedWhileActive.get())
        assertEquals(1, abortCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun `worker exiting early defers close until stopAndClose is called`() {
        val exited = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        lateinit var lease: NativeWorkerLease

        lease = NativeWorkerLease(
            name = "early-eof",
            onAbort = {},
            closeResources = { closeCount.incrementAndGet() },
        )

        val worker = Thread {
            try {
                // Simulate natural EOF exit before control thread requests close.
            } finally {
                lease.onWorkerExit()
                exited.countDown()
            }
        }
        lease.attachThread(worker)
        worker.start()
        assertTrue(exited.await(2, TimeUnit.SECONDS))
        worker.join(2_000L)

        assertTrue(lease.hasWorkerExited)
        assertEquals(0, closeCount.get(), "close must stay deferred until stopAndClose")

        assertTrue(lease.stopAndClose(waitForThread = true, joinTimeoutMs = 2_000L))
        assertEquals(1, closeCount.get())
    }

    @Test
    fun `stuck worker past join timeout defers close to worker exit`() {
        val enteredBlocked = CountDownLatch(1)
        val releaseBlocked = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val workerInNative = AtomicBoolean(false)
        val closedWhileBlocked = AtomicBoolean(false)
        val abortCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        lateinit var lease: NativeWorkerLease

        lease = NativeWorkerLease(
            name = "stuck-native",
            onAbort = { abortCount.incrementAndGet() },
            closeResources = {
                if (workerInNative.get()) closedWhileBlocked.set(true)
                closeCount.incrementAndGet()
            },
        )

        val worker = Thread {
            workerInNative.set(true)
            enteredBlocked.countDown()
            try {
                // Simulate an uninterruptible blocking recv/poll inside libavformat.
                while (releaseBlocked.count > 0L) {
                    try {
                        releaseBlocked.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Intentionally ignored to simulate native poll ignoring Thread.interrupt().
                    }
                }
            } finally {
                workerInNative.set(false)
                lease.onWorkerExit()
                workerExited.countDown()
            }
        }
        lease.attachThread(worker)
        worker.start()
        assertTrue(enteredBlocked.await(2, TimeUnit.SECONDS))

        assertFalse(lease.stopAndClose(waitForThread = true, joinTimeoutMs = 50L))
        assertEquals(1, abortCount.get())
        assertEquals(0, closeCount.get(), "resources must NOT be freed while worker is still inside native code")
        assertFalse(closedWhileBlocked.get())

        releaseBlocked.countDown()
        assertTrue(workerExited.await(2, TimeUnit.SECONDS))
        worker.join(2_000L)

        assertFalse(closedWhileBlocked.get())
        assertEquals(1, closeCount.get(), "deferred close must run once when worker exits")
    }

    @Test
    fun `concurrent stopAndClose and onWorkerExit close exactly once after worker finishes`() {
        repeat(100) { iter ->
            val go = CountDownLatch(1)
            val workerActive = AtomicBoolean(true)
            val closedWhileActive = AtomicBoolean(false)
            val closeCount = AtomicInteger(0)
            lateinit var lease: NativeWorkerLease

            lease = NativeWorkerLease(
                name = "race-$iter",
                onAbort = {},
                closeResources = {
                    if (workerActive.get()) closedWhileActive.set(true)
                    closeCount.incrementAndGet()
                },
            )

            val worker = Thread {
                try {
                    go.await(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // Closer may interrupt worker before it passes the start latch.
                } finally {
                    workerActive.set(false)
                    lease.onWorkerExit()
                }
            }
            lease.attachThread(worker)
            worker.start()

            val closer = Thread {
                go.await(2, TimeUnit.SECONDS)
                lease.stopAndClose(waitForThread = false, joinTimeoutMs = 0L)
            }
            closer.start()
            go.countDown()

            worker.join(2_000L)
            closer.join(2_000L)
            assertFalse(closedWhileActive.get(), "iteration $iter closed resources while worker was still active")
            assertEquals(1, closeCount.get(), "iteration $iter must close resources exactly once")
        }
    }

    @Test
    fun `tryTransferOwnership succeeds cleanly without abort or close when worker exits in time`() {
        val started = CountDownLatch(1)
        val abortCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        lateinit var lease: NativeWorkerLease

        lease = NativeWorkerLease(
            name = "transfer-ok",
            onAbort = { abortCount.incrementAndGet() },
            closeResources = { closeCount.incrementAndGet() },
        )

        val worker = Thread {
            started.countDown()
            try {
                while (!lease.isStopRequested) {
                    Thread.sleep(5L)
                }
            } catch (_: InterruptedException) {
                // Stop requested.
            } finally {
                lease.onWorkerExit()
            }
        }
        lease.attachThread(worker)
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))

        assertTrue(lease.tryTransferOwnership(joinTimeoutMs = 2_000L))
        assertEquals(0, abortCount.get(), "ownership transfer must not abort open demuxer")
        assertEquals(0, closeCount.get(), "ownership transfer must leave resources open")
    }

    @Test
    fun `tryTransferOwnership aborts and defers close when worker is stuck`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val abortCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        lateinit var lease: NativeWorkerLease

        lease = NativeWorkerLease(
            name = "transfer-stuck",
            onAbort = { abortCount.incrementAndGet() },
            closeResources = { closeCount.incrementAndGet() },
        )

        val worker = Thread {
            entered.countDown()
            try {
                while (release.count > 0L) {
                    try {
                        release.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Ignore interrupt to simulate stuck native call.
                    }
                }
            } finally {
                lease.onWorkerExit()
                exited.countDown()
            }
        }
        lease.attachThread(worker)
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))

        assertFalse(lease.tryTransferOwnership(joinTimeoutMs = 50L))
        assertEquals(1, abortCount.get())
        assertEquals(0, closeCount.get())

        release.countDown()
        assertTrue(exited.await(2, TimeUnit.SECONDS))
        worker.join(2_000L)
        assertEquals(1, closeCount.get())
    }

    @Test
    fun `signalStop is non-blocking and never closes resources`() {
        val abortCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val lease = NativeWorkerLease(
            name = "signal-only",
            onAbort = { abortCount.incrementAndGet() },
            closeResources = { closeCount.incrementAndGet() },
        )

        lease.signalStop()
        assertTrue(lease.isStopRequested)
        assertEquals(1, abortCount.get())
        assertEquals(0, closeCount.get())
    }
}
