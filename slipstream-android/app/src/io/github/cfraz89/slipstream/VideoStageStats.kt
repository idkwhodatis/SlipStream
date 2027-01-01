package io.github.cfraz89.slipstream

import java.util.Locale

/** Counts wall-clock durations until the next summary. */
internal class StageDurations {
    private var count = 0
    private var sum = 0L
    private var max = 0L

    @Synchronized
    fun add(ns: Long) {
        count++
        sum += ns
        max = maxOf(max, ns)
    }

    internal data class Summary(val count: Int, val sumNs: Long, val maxNs: Long) {
        override fun toString(): String = if (count == 0) "n/a" else String.format(
            Locale.ROOT, "%.2f/%.2f/%d", sumNs / count / 1_000_000.0, maxNs / 1_000_000.0, count,
        )
    }

    @Synchronized
    fun snapshot(): Summary {
        val value = Summary(count, sum, max)
        count = 0
        sum = 0
        max = 0
        return value
    }

    fun take(): String = snapshot().toString()
}

/** Local wall-clock durations. No frames or samples are retained. */
internal class VideoStageStats {
    private val texture = StageDurations()
    private val draw = StageDurations()
    private val swap = StageDurations()
    private val callbackAge = StageDurations()
    private val callbackWork = StageDurations()
    private var presentationFailures = 0
    private var swapFailures = 0
    private var unmatchedPts = 0
    private val pts = LongArray(256) { NO_PTS }
    private val submitted = LongArray(pts.size)
    private var nextSlot = 0

    @Synchronized
    fun acquired(durationNs: Long) {
        texture.add(durationNs)
    }

    /** Entered before swapping: an encoder callback can arrive while the swap is still running. */
    @Synchronized
    fun submitting(ptsUs: Long, atNs: Long, drawNs: Long, presentationOk: Boolean) {
        draw.add(drawNs)
        if (!presentationOk) {
            presentationFailures++
            return
        }
        pts[nextSlot] = ptsUs
        submitted[nextSlot] = atNs
        nextSlot = (nextSlot + 1) % pts.size
    }

    @Synchronized
    fun swapped(ptsUs: Long, durationNs: Long, success: Boolean) {
        swap.add(durationNs)
        if (!success) {
            swapFailures++
            val slot = find(ptsUs)
            if (slot >= 0) pts[slot] = NO_PTS
        }
    }

    /** Exact EGL presentation-time matching; some encoders may transform/drop timestamps. */
    @Synchronized
    fun output(ptsUs: Long, atNs: Long) {
        val slot = find(ptsUs)
        if (slot < 0) {
            unmatchedPts++
            return
        }
        val age = atNs - submitted[slot]
        pts[slot] = NO_PTS
        if (age >= 0L) callbackAge.add(age) else unmatchedPts++
    }

    /** Includes the output callback's sample writing, JNI forwarding and buffer release. */
    @Synchronized
    fun handled(durationNs: Long) {
        callbackWork.add(durationNs)
    }

    private fun find(ptsUs: Long): Int {
        if (ptsUs == NO_PTS) return -1
        // Most outputs match one of the most recent submitted timestamps.
        var slot = (nextSlot + pts.size - 1) % pts.size
        repeat(pts.size) {
            if (pts[slot] == ptsUs) return slot
            slot = (slot + pts.size - 1) % pts.size
        }
        return -1
    }

    private data class Snapshot(
        val texture: StageDurations.Summary,
        val draw: StageDurations.Summary,
        val swap: StageDurations.Summary,
        val age: StageDurations.Summary,
        val work: StageDurations.Summary,
        val presentationFailures: Int,
        val swapFailures: Int,
        val unmatchedPts: Int,
    )

    /** The timestamp history outlives a reporting window; a late callback can still match. */
    @Synchronized
    private fun snapshot(): Snapshot {
        val result = Snapshot(
            texture.snapshot(), draw.snapshot(), swap.snapshot(), callbackAge.snapshot(), callbackWork.snapshot(),
            presentationFailures, swapFailures, unmatchedPts,
        )
        presentationFailures = 0
        swapFailures = 0
        unmatchedPts = 0
        return result
    }

    fun take(): String {
        val s = snapshot()
        return "stageMs(avg/max/n): texture=${s.texture} draw=${s.draw} swap=${s.swap} " +
            "submitToCallback=${s.age} callbackWork=${s.work} presentationFailures=${s.presentationFailures} " +
            "swapFailures=${s.swapFailures} unmatchedPts=${s.unmatchedPts}"
    }

    private companion object {
        const val NO_PTS = Long.MIN_VALUE
    }
}

/** Aggregate CPU time for this process; 100 means one fully occupied core. */
internal class ProcessCpuShare(private var cpuMs: Long, private var wallMs: Long) {
    fun take(cpu: Long, wall: Long): Double? {
        val used = cpu - cpuMs
        val elapsed = wall - wallMs
        cpuMs = cpu
        wallMs = wall
        return if (elapsed > 0L && used >= 0L) 100.0 * used / elapsed else null
    }
}
