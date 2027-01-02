package io.github.cfraz89.slipstream

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** GL requests may stop waiting without interrupting the GL thread's resource ownership. */
internal fun <T> awaitRelayRequest(task: FutureTask<T>, timeoutMs: Long?): T {
    val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
    var interrupted = false
    try {
        while (true) {
            try {
                return if (deadline == null) task.get()
                else task.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
            } catch (ignored: InterruptedException) {
                interrupted = true
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            } catch (e: TimeoutException) {
                task.cancel(false)
                throw e
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/** Waits without transferring resource ownership if the caller is interrupted. */
internal fun awaitThreadExit(thread: Thread, timeoutMs: Long?): Boolean {
    if (thread === Thread.currentThread()) return false
    val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
    var interrupted = false
    try {
        while (thread.isAlive) {
            try {
                if (deadline == null) thread.join() else {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) return false
                    thread.join(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
                }
            } catch (ignored: InterruptedException) {
                interrupted = true
            }
        }
        return true
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

internal fun awaitSignal(signal: CountDownLatch, timeoutMs: Long?): Boolean {
    val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
    var interrupted = false
    try {
        while (true) {
            try {
                if (deadline == null) {
                    signal.await()
                    return true
                }
                return signal.await(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
            } catch (ignored: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/** No replacement encoder until the last EGL consumer and codec have both retired. */
internal class EncoderLease {
    private val owner = AtomicReference<Any?>()

    fun acquire(token: Any): Boolean = owner.compareAndSet(null, token)

    fun release(token: Any): Boolean = owner.compareAndSet(token, null)

    val occupied: Boolean get() = owner.get() != null
}

/** The display close remains owned by its worker after any caller's timed wait. */
internal class ProducerClose(action: () -> Unit) {
    private val done = CountDownLatch(1)
    private var succeeded = false

    init {
        Thread({
            try {
                action()
                succeeded = true
            } catch (ignored: Exception) {
                // The caller must retain the producer lease on a failed close.
            } finally {
                done.countDown()
            }
        }, "slipstream-display-retire").apply { isDaemon = true; start() }
    }

    fun await(timeoutMs: Long?): Boolean = awaitSignal(done, timeoutMs) && succeeded
}

/** One retirement owner; only disconnects the codec consumer early if graceful GL cleanup stalls. */
internal class EncoderTeardown(
    private val awaitProducers: () -> Boolean,
    private val awaitRelay: (Long?) -> Boolean,
    private val retireCodec: () -> Boolean,
    private val releaseSurface: () -> Unit,
    private val warning: (String) -> Unit,
) {
    fun finish(): Boolean {
        if (!awaitProducers()) warning("Display close stalled; retiring the video pipeline")
        val graceful = awaitRelay(RELAY_GRACE_MS)
        if (!graceful) warning("Relay close stalled; disconnecting the encoder consumer")
        val codecReleased = retireCodec()
        // Never release the Surface wrapper while EGL still owns it, even after a driver stall.
        if (!graceful && !awaitRelay(null)) return false
        releaseSurface()
        return codecReleased
    }

    private companion object {
        const val RELAY_GRACE_MS = 1500L
    }
}

/** A stale or draining callback still owns an output index until it returns it. */
internal inline fun consumeEncoderOutput(active: () -> Boolean, release: () -> Unit, process: () -> Unit) {
    try {
        if (active()) process()
    } finally {
        release()
    }
}
