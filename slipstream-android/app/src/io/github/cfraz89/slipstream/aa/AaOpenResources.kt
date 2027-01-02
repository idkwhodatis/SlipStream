package io.github.cfraz89.slipstream.aa

/** One projection's resources; the AndroidAuto monitor serializes startup and retirement. */
internal class AaOpenResources {
    private val pending = ArrayDeque<() -> Unit>()

    val retired get() = pending.isEmpty()

    /** Install rollback before an operation that can have partially succeeded when it throws. */
    fun defer(release: () -> Unit) {
        pending.addLast(release)
    }

    fun <T> acquire(resource: T, acquire: (T) -> Unit, release: (T) -> Unit) {
        defer { release(resource) }
        acquire(resource)
    }

    /** Radio performance locks are opportunistic; still retire any partially acquired resource. */
    fun optional(start: () -> Unit, failed: (RuntimeException) -> Unit) {
        try {
            start()
        } catch (e: RuntimeException) {
            failed(e)
        }
    }

    fun <T> opening(start: () -> T): T = try {
        start()
    } catch (e: Exception) {
        try {
            close()
        } catch (cleanup: Exception) {
            if (cleanup !== e) e.addSuppressed(cleanup)
        }
        throw e
    }

    /** An unsuccessful step must not prevent other cleanup, nor count as a completed retirement. */
    fun close() {
        val failed = ArrayDeque<() -> Unit>()
        var failure: Exception? = null
        while (pending.isNotEmpty()) {
            val release = pending.removeLast()
            try {
                release()
            } catch (e: Exception) {
                failed.addFirst(release)
                val previous = failure
                if (previous == null) failure = e else if (previous !== e) previous.addSuppressed(e)
            }
        }
        pending.addAll(failed)
        failure?.let { throw (it as? RuntimeException ?: IllegalStateException("AA retirement failed", it)) }
    }
}
