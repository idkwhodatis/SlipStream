package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class EncoderTeardownTest {
    private val order = mutableListOf<String>()

    private fun teardown(
        producers: Boolean = true,
        graceful: Boolean = true,
        relayExited: Boolean = true,
        codecReleased: Boolean = true,
    ) = EncoderTeardown(
        awaitProducers = { order += "producers"; producers },
        awaitRelay = { timeout ->
            order += if (timeout == null) "relay-exit" else "relay-grace"
            if (timeout == null) relayExited else graceful
        },
        retireCodec = { order += "codec"; codecReleased },
        releaseSurface = { order += "surface" },
        warning = { order += "warning" },
    )

    @Test
    fun gracefulStopLeavesConsumerConnectedWhileRelayExits() {
        assertTrue(teardown().finish())
        assertEquals(listOf("producers", "relay-grace", "codec", "surface"), order)
    }

    @Test
    fun blockedSwapDisconnectsConsumerBeforeWaitingForGlExit() {
        assertTrue(teardown(graceful = false).finish())
        assertEquals(listOf("producers", "relay-grace", "warning", "codec", "relay-exit", "surface"), order)
    }

    @Test
    fun unresolvedGlOwnershipNeverReleasesOutputSurface() {
        assertFalse(teardown(producers = false, graceful = false, relayExited = false).finish())
        assertEquals(listOf("producers", "warning", "relay-grace", "warning", "codec", "relay-exit"), order)
    }

    @Test
    fun codecReleaseFailureIsNotSuccessfulRetirement() {
        assertFalse(teardown(codecReleased = false).finish())
        assertEquals(listOf("producers", "relay-grace", "codec", "surface"), order)
    }

    @Test
    fun deferredRetirementKeepsExclusiveEncoderLease() {
        val lease = EncoderLease()
        val old = Any()
        val new = Any()
        assertFalse(lease.occupied)
        assertTrue(lease.acquire(old))
        assertTrue(lease.occupied)
        assertFalse(lease.acquire(new))
        lease.release(new)
        assertFalse(lease.acquire(new))
        lease.release(old)
        assertFalse(lease.occupied)
        assertTrue(lease.acquire(new))
        lease.release(old)
        assertFalse(lease.acquire(old))
    }

    @Test(timeout = 3000)
    fun timedOutDisplayCloseRemainsOwnedUntilStopCanRetireIt() {
        val lease = EncoderLease()
        val owner = Any()
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        assertTrue(lease.acquire(owner))
        val close = ProducerClose {
            calls.incrementAndGet()
            entered.countDown()
            finish.await()
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(close.await(10L))
            assertTrue(lease.occupied)
            assertFalse(lease.acquire(Any()))
            assertFalse(close.await(10L))
        } finally {
            finish.countDown()
            assertTrue(close.await(1_000L))
            assertTrue(lease.release(owner))
        }
        assertFalse(lease.occupied)
        assertEquals(1, calls.get())
    }

    @Test
    fun staleAndDrainingOutputsStillReturnTheirBuffer() {
        consumeEncoderOutput(active = { false }, release = { order += "release" }) {
            order += "forward"
        }
        assertEquals(listOf("release"), order)
    }

    @Test
    fun processingErrorReturnsOutputBufferOnce() {
        assertThrows(IllegalStateException::class.java) {
            consumeEncoderOutput(active = { true }, release = { order += "release" }) {
                order += "forward"
                error("codec gone")
            }
        }
        assertEquals(listOf("forward", "release"), order)
    }

    @Test(timeout = 3000)
    fun timeoutDoesNotInterruptAnInFlightGlRequestOrPretendThreadExited() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val task = FutureTask {
            entered.countDown()
            finish.await()
        }
        val thread = Thread(task).apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { awaitRelayRequest(task, 10L) }
            assertTrue(task.isCancelled)
            assertFalse(awaitThreadExit(thread, 10L))
        } finally {
            finish.countDown()
            assertTrue(awaitThreadExit(thread, 1_000L))
        }
    }

    @Test
    fun cancelledSurfaceRequestReleasesItsWaitingCaller() {
        val task = FutureTask { error("cancelled request must not run") }
        assertTrue(task.cancel(false))
        assertThrows(CancellationException::class.java) { awaitRelayRequest(task, null) }
    }
    @Test fun producerCloseExceptionIsNotSuccessfulRetirement() {
        val close = ProducerClose { error("producer still attached") }
        assertFalse(close.await(1000L))
        assertFalse(close.await(null))
    }

}
