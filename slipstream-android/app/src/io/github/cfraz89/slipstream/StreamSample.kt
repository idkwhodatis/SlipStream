package io.github.cfraz89.slipstream

import java.io.IOException
import java.io.OutputStream

/** A partial diagnostic sample is closed on retirement, even if no more encoder callbacks arrive. */
internal class StreamSample(private val limit: Int, private val failed: (IOException) -> Unit) {
    @Volatile var active = true
        private set
    private var count = 0
    private var output: OutputStream? = null

    @Synchronized
    fun append(open: () -> OutputStream?, bytes: () -> ByteArray) {
        if (!active) return
        try {
            val target = output ?: open()?.also { output = it } ?: return close()
            target.write(bytes())
            if (++count == limit) close()
        } catch (e: IOException) {
            close()
            failed(e)
        }
    }

    fun retire() {
        if (!active) return
        active = false
        // Diagnostic I/O must not hold the video retirement lease.
        Thread(::close, "slipstream-sample-retire").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun close() {
        active = false
        val target = output
        output = null
        try {
            target?.close()
        } catch (e: IOException) {
            failed(e)
        }
    }
}
