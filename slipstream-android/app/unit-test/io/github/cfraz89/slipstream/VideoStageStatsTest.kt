package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStageStatsTest {
    private val stats = VideoStageStats()

    private fun ms(value: Long) = value * 1_000_000L

    @Test
    fun separateStagesReportWallClockDurationsAndCounts() {
        stats.acquired(ms(1))
        stats.acquired(ms(3))
        stats.submitting(1000, ms(20), ms(4), presentationOk = true)
        stats.swapped(1000, ms(5), success = true)
        stats.output(1000, ms(30))
        stats.handled(ms(2))

        assertEquals(
            "stageMs(avg/max/n): texture=2.00/3.00/2 draw=4.00/4.00/1 swap=5.00/5.00/1 " +
                "submitToCallback=10.00/10.00/1 callbackWork=2.00/2.00/1 " +
                "presentationFailures=0 swapFailures=0 unmatchedPts=0",
            stats.take(),
        )
        assertEquals(
            "stageMs(avg/max/n): texture=n/a draw=n/a swap=n/a submitToCallback=n/a callbackWork=n/a " +
                "presentationFailures=0 swapFailures=0 unmatchedPts=0",
            stats.take(),
        )
    }

    @Test
    fun outputMatchesExactPtsAcrossReportingWindowsAndDuringSwap() {
        stats.submitting(121, ms(10), ms(2), presentationOk = true)
        assertTrue(stats.take().contains("submitToCallback=n/a"))
        // A callback may arrive before eglSwapBuffers returns.
        stats.output(121, ms(14))
        stats.swapped(121, ms(5), success = true)
        assertTrue(stats.take().contains("submitToCallback=4.00/4.00/1"))
        // The same PTS cannot consume that submission twice.
        stats.output(121, ms(18))
        assertTrue(stats.take().contains("submitToCallback=n/a"))
    }

    @Test
    fun failedPresentationOrSwapAndUnknownOutputStayUnmatched() {
        stats.submitting(101, ms(10), ms(2), presentationOk = false)
        stats.swapped(101, ms(3), success = true)
        stats.submitting(102, ms(20), ms(2), presentationOk = true)
        stats.swapped(102, ms(3), success = false)
        stats.output(101, ms(40))
        stats.output(102, ms(40))
        stats.output(103, ms(40))
        assertTrue(stats.take().endsWith("presentationFailures=1 swapFailures=1 unmatchedPts=3"))
    }

    @Test
    fun timestampHistoryIsBoundedAndNeverSubstitutesDifferentFrames() {
        repeat(257) { i ->
            val pts = i + 100L
            stats.submitting(pts, ms(i.toLong()), 0L, presentationOk = true)
        }
        stats.output(100, ms(300))
        stats.output(356, ms(300))
        val line = stats.take()
        assertTrue(line.contains("submitToCallback=44.00/44.00/1"))
        assertTrue(line.endsWith("unmatchedPts=1"))
    }

    @Test
    fun processCpuShareCanExceedOneCoreAndAvoidsInvalidMeasurements() {
        val cpu = ProcessCpuShare(cpuMs = 100, wallMs = 1000)
        assertEquals(160.0, cpu.take(8100, 6000)!!, 0.0001)
        assertNull(cpu.take(8100, 6000))
        assertNull(cpu.take(0, 6001))
        assertEquals(12.5, cpu.take(125, 7001)!!, 0.0001)
    }
}
