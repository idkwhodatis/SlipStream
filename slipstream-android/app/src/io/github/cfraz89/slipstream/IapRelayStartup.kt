package io.github.cfraz89.slipstream

import java.io.Closeable
import java.io.IOException

/**
 * Own both ends until relay startup completes. The native call takes ownership of
 * the detached core descriptor even when it cannot create a session.
 */
internal fun <T : Closeable> startIapRelay(ours: T, core: T, start: (T, T) -> Long): Long {
    var started = false
    try {
        val handle = core.use {
            start(ours, it).takeIf { handle -> handle != 0L }
                ?: throw IOException("Could not open the native session")
        }
        started = true
        return handle
    } finally {
        if (!started) {
            try {
                ours.close()
            } catch (ignored: IOException) {
                // Preserve the original startup exception.
            }
        }
    }
}
