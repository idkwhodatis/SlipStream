package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayTimestampsTest {
    @Test
    fun microsecondPrecisionAcrossBurstsAndOlderTimes() {
        val stamps = RelayTimestamps(30)
        val inputs = listOf(10_000_001L, 10_000_999L, 10_000_000L, 9_000_000L, 10_000_999L)
        val times = inputs.map { stamps.next(it) / 1_000L }
        assertEquals(listOf(10_000L, 10_001L, 10_002L, 10_003L, 10_004L), times)
    }

    @Test
    fun frameJitterDoesNotAccumulateUnboundedLead() {
        val stamps = RelayTimestamps(30)
        val first = 100_000_000L
        val frames = (0..300).map { i ->
            val now = first + i * 33_333_333L + if (i % 2 == 0) 0L else -1_000_000L
            val pts = stamps.next(now)
            assertTrue(pts - now <= 16_667_000L)
            pts
        }
        assertTrue(frames.zipWithNext().all { (a, b) -> b / 1_000L > a / 1_000L })
    }

    @Test
    fun stillScreenAndSyncRedrawUseSameClock() {
        val stamps = RelayTimestamps(30)
        assertEquals(100_000_000L, stamps.next(100_000_000L))
        assertEquals(200_000_000L, stamps.next(200_000_000L))
        assertEquals(200_001_000L, stamps.next(200_000_100L))
        assertEquals(300_000_000L, stamps.next(300_000_000L))
    }
}
