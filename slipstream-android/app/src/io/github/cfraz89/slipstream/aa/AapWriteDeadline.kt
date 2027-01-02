package io.github.cfraz89.slipstream.aa

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Socket SO_TIMEOUT only bounds reads. The TLS writer must hold its ordering
 * monitor through the write, so a peer that stops reading can also strand
 * control/ping, microphone cancellation and the read loop behind that monitor.
 * Retire the exact connection independently instead of retrying a partial TLS record.
 */
internal class AapWriteDeadline(private val timeoutMs: Long, private val abort: () -> Unit) {
    private companion object {
        const val PENDING = 0
        const val FINISHED = 1
        const val EXPIRED = 2
        val deadlines = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "slipstream-aa-write-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }

    fun write(block: () -> Unit): Boolean {
        val state = AtomicInteger(PENDING)
        val timeout = deadlines.schedule({
            if (state.compareAndSet(PENDING, EXPIRED)) abort()
        }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            block()
            // A write racing a timeout is not a successful send once the timeout owns it.
            state.compareAndSet(PENDING, FINISHED)
        } finally {
            state.compareAndSet(PENDING, FINISHED)
            timeout.cancel(false)
        }
    }
}
