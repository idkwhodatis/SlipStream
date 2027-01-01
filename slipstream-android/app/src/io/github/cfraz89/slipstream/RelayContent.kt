package io.github.cfraz89.slipstream

/** GL-thread state: only an actual picture from the dedicated AA producer qualifies. */
internal class RelayContent {
    private var generation = 0L
    private var aa = false
    private var submitted = false

    fun replace(aaContent: Boolean): Long {
        aa = aaContent
        submitted = false
        return ++generation
    }

    /** A black idle draw, notice, or failed swap is not readiness. */
    fun submitted(hasPicture: Boolean, swapSucceeded: Boolean): Long? {
        if (!aa || submitted || !hasPicture || !swapSucceeded) return null
        submitted = true
        return generation
    }
}
