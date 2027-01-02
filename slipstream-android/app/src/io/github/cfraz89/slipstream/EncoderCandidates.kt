package io.github.cfraz89.slipstream

import java.io.IOException

/** Candidate creation and setup can also fail, before the format is ever passed to the codec. */
internal interface EncoderCandidates<C : Any, F> {
    fun format(): F
    fun create(name: String?): C
    fun own(codec: C?)
    fun prepare(codec: C, format: F)
    fun configure(codec: C, format: F)
    fun release(codec: C)
    fun refused(name: String?, codec: C?, format: F, failure: Exception, first: Boolean)
    fun drop(format: F, key: String)
    fun retry(name: String?, key: String)
}

/** A rejected codec must really retire before the next candidate can own the native encoder. */
internal fun <C : Any, F> EncoderCandidates<C, F>.select(
    names: List<String?>, optionalKeys: List<String>,
): C {
    var lastFailure: Exception? = null
    for (name in names) {
        val format = format()
        var dropped = 0
        while (true) {
            var codec: C? = null
            var prepared = false
            try {
                codec = create(name)
                own(codec)
                if (dropped == 0) prepare(codec, format)
                prepared = true
                configure(codec, format)
                return codec
            } catch (e: IOException) {
                lastFailure = e
            } catch (e: RuntimeException) {
                lastFailure = e
            }
            try {
                refused(name, codec, format, checkNotNull(lastFailure), dropped == 0)
            } finally {
                if (codec != null) {
                    // If release throws, do not clear ownership or allocate another codec.
                    release(codec)
                    own(null)
                }
            }
            if (!prepared) break
            val key = optionalKeys.getOrNull(dropped++) ?: break
            retry(name, key)
            drop(format, key)
        }
    }
    throw lastFailure as? RuntimeException ?: IllegalStateException("No encoder could be configured", lastFailure)
}
