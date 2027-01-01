package io.github.cfraz89.slipstream.aa

/** AAP DATA timestamp deltas in raw wire ticks; no inferred units or wall-clock alignment. */
internal class AaCadence {
    data class Snapshot(
        val pictures: Long, val timed: Long, val epoch: Long, val deltas: Long,
        val min: ULong?, val max: ULong?, val duplicates: Long, val missing: Long,
    )

    private var last: ULong? = null
    private var pictures = 0L
    private var timed = 0L
    private var epoch = 0L
    private var deltas = 0L
    private var min: ULong? = null
    private var max: ULong? = null
    private var duplicates = 0L
    private var missing = 0L

    /** Invalid, unsigned backwards or wrap: start a new segment, never subtract across it. */
    @Synchronized
    fun picture(timestamp: ULong?) {
        pictures++
        if (timestamp == null) {
            missing++
            if (last != null) beginEpoch()
            return
        }
        timed++
        val prior = last
        if (prior != null) {
            when {
                timestamp < prior -> beginEpoch()
                timestamp == prior -> duplicates++
                else -> {
                    val delta = timestamp - prior
                    deltas++
                    min = min?.let { minOf(it, delta) } ?: delta
                    max = max?.let { maxOf(it, delta) } ?: delta
                }
            }
        }
        last = timestamp
    }

    private fun beginEpoch() {
        epoch++
        last = null
        clearDeltas()
    }

    private fun clearDeltas() {
        deltas = 0
        min = null
        max = null
        duplicates = 0
    }

    @Synchronized
    fun take(): Snapshot {
        val result = Snapshot(pictures, timed, epoch, deltas, min, max, duplicates, missing)
        clearDeltas()
        missing = 0
        return result
    }
}
