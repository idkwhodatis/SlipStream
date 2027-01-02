package io.github.cfraz89.slipstream

/**
 * A failed transaction is not proof that a remote producer detached. If its
 * Binder is known dead, its process cannot still submit frames itself.
 */
internal inline fun confirmDisplayProducerClose(
    close: () -> Unit, remoteAlive: () -> Boolean, gone: (Exception) -> Unit,
) {
    try {
        close()
    } catch (e: Exception) {
        if (remoteAlive()) throw IllegalStateException("Display producer close unconfirmed", e)
        gone(e)
    }
}

/** Saving the previous app is advisory; failure must not skip surface detach. */
internal inline fun <T> detachRemembering(
    remember: () -> T?, warning: (Exception) -> Unit, detach: () -> Unit,
): T? {
    val previous = try {
        remember()
    } catch (e: Exception) {
        warning(e)
        null
    }
    detach()
    return previous
}
