package io.github.cfraz89.slipstream

/** A dequeued callback must not re-arm after its owner or key has retired. */
internal class RepeatLoop<K>(
    private val monitor: Any,
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val initialMs: Long,
    private val nextMs: (Int) -> Long,
) {
    private var current: Entry? = null

    private inner class Entry(val key: K, val valid: () -> Boolean, val tick: () -> Unit) : Runnable {
        private var count = 0
        override fun run() = synchronized(monitor) {
            if (current !== this) return@synchronized
            if (!valid()) {
                stop()
                return@synchronized
            }
            tick()
            if (current === this && valid()) post(this, nextMs(++count))
            else if (current === this) stop()
            Unit
        }
    }

    fun start(key: K, valid: () -> Boolean, tick: () -> Unit) = synchronized(monitor) {
        stop()
        current = Entry(key, valid, tick).also { post(it, initialMs) }
    }

    fun stop(key: K? = null) = synchronized(monitor) {
        val old = current ?: return@synchronized
        if (key != null && old.key != key) return@synchronized
        current = null
        remove(old)
    }
}
