package io.github.cfraz89.slipstream

/** Presentation times in the encoder's microsecond domain, shared by all relay draws. */
internal class RelayTimestamps(fps: Int) {
    private val frameUs = 1_000_000L / fps
    private var previousUs: Long? = null

    fun next(nowNs: Long): Long {
        val nowUs = nowNs / 1_000L
        val timestampUs = previousUs?.let { previous ->
            val earliest = previous + frameUs
            when {
                nowUs >= earliest -> nowUs
                earliest - nowUs <= frameUs / 2 -> earliest
                else -> maxOf(nowUs, previous + 1)
            }
        } ?: nowUs
        previousUs = timestampUs
        return timestampUs * 1_000L
    }
}
