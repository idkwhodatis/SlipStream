package io.github.cfraz89.slipstream

import java.util.concurrent.CountDownLatch

/**
 * Preview and live use the same producer, even though their callers run on different workers.
 * A pending live stream revokes the preview immediately and waits for actual cleanup, not just
 * its logical close. No preview may open while a live claim is waiting or in use.
 */
internal class DisplayLease {
    class Preview internal constructor() {
        @Volatile internal var revoked = false
        internal val retired = CountDownLatch(1)
    }

    private var live: Any? = null
    private var preview: Preview? = null

    @Synchronized
    fun beginPreview(): Preview? {
        if (live != null || preview != null) return null
        return Preview().also { preview = it }
    }

    @Synchronized
    fun owns(token: Preview): Boolean = preview === token && !token.revoked

    @Synchronized
    fun retirePreview(token: Preview) {
        if (preview !== token) return
        token.revoked = true
        preview = null
        token.retired.countDown()
    }

    @Synchronized
    fun revokePreview(token: Preview) {
        if (preview === token) token.revoked = true
    }

    fun acquireLive(token: Any, timeoutMs: Long, retire: (Preview) -> Unit): Boolean {
        val previous = synchronized(this) {
            if (live != null) return false
            live = token
            preview?.also { it.revoked = true }
        }
        var acquired = false
        try {
            if (previous != null) {
                retire(previous)
                if (!awaitSignal(previous.retired, timeoutMs)) return false
            }
            acquired = true
            return true
        } finally {
            if (!acquired) releaseLive(token)
        }
    }

    @Synchronized
    fun releaseLive(token: Any): Boolean {
        if (live !== token) return false
        live = null
        return true
    }

    @Synchronized
    fun ownsLive(token: Any): Boolean = live === token

    val liveOccupied: Boolean
        @Synchronized get() = live != null
}
