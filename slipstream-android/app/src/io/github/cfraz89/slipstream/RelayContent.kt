package io.github.cfraz89.slipstream

/**
 * Producer readiness, separate from the retained picture on the GL thread. Retirement
 * can come from a decoder thread while a swap is pending; the callback is serialized
 * with the generation change and must not acquire a relay lifecycle or surface lock.
 */
internal class RelayContent(private val publish: (Long, Boolean) -> Unit = { _, _ -> }) {
    private var generation = 0L
    private var aa = false
    private var submitted = false

    @Synchronized
    fun replace(aaContent: Boolean): Long {
        aa = aaContent
        submitted = false
        return (++generation).also { publish(it, false) }
    }

    /** Revoke the current producer without removing its last texture or waiting for GL. */
    @Synchronized
    fun retire(owner: Long): Boolean {
        if (!aa || generation != owner) return false
        aa = false
        submitted = false
        // A newer generation also makes a delayed old readiness ineligible in native.
        publish(++generation, false)
        return true
    }

    /** A black idle draw, notice, retired producer, or failed swap is not readiness. */
    @Synchronized
    fun submitted(hasPicture: Boolean, swapSucceeded: Boolean): Long? {
        if (!aa || submitted || !hasPicture || !swapSucceeded) return null
        submitted = true
        return generation.also { publish(it, true) }
    }
}
