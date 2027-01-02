package io.github.cfraz89.slipstream

import java.util.concurrent.atomic.AtomicBoolean

/** A blocked native producer may retain its lease, but must not retain the preview command worker. */
internal class PreviewRetirement(private val retire: () -> Boolean) {
    private val running = AtomicBoolean()
    @Volatile private var completed = false

    fun request() {
        if (completed || !running.compareAndSet(false, true)) return
        if (completed) {
            running.set(false)
            return
        }
        Thread({
            try {
                completed = retire()
            } finally {
                running.set(false)
            }
        }, "slipstream-preview-retire").apply { isDaemon = true; start() }
    }
}
