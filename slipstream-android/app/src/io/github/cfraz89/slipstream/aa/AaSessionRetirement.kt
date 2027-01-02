package io.github.cfraz89.slipstream.aa

/** A stopped session may still own a decoder. Concurrent closers must observe retirement, not just running=false. */
internal class AaSessionRetirement {
    private var started = false
    private var finished = false
    private var failure: Exception? = null

    @Synchronized
    fun retire(action: () -> Unit) {
        failure?.let { throw it }
        if (finished) return
        check(!started) { "Reentrant AA session retirement" }
        started = true
        try {
            action()
            finished = true
        } catch (e: Exception) {
            // No subsequent caller can count an unconfirmed retirement as a successful close.
            failure = e
            throw e
        }
    }
}

/** Failure of one cleanup must not skip other independently owned resources. */
internal fun retireAaResources(vararg release: () -> Unit) {
    var failure: Exception? = null
    for (action in release) {
        try {
            action()
        } catch (e: Exception) {
            val previous = failure
            if (previous == null) failure = e else if (previous !== e) previous.addSuppressed(e)
        }
    }
    failure?.let { throw it }
}
