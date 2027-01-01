package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.sqrt

class Pcm16WindowStatsTest {
    @Test
    fun countsBothRailsAndMeasuresRmsWithoutChangingSamples() {
        val window = Pcm16WindowStats(5)
        val original = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, 0, -16384, 16384)
        val samples = original.copyOf()
        val stats = checkNotNull(window.observe(samples))
        val expectedRms = sqrt((32768.0 * 32768 + 32767.0 * 32767 + 2 * 16384.0 * 16384) / 5)
        assertEquals(5L, stats.samples)
        assertEquals(32768, stats.peak)
        assertEquals(2L, stats.fullScaleSamples)
        assertEquals(0.4, stats.fullScaleRatio, 0.0)
        assertEquals(1L, stats.zeroSamples)
        assertEquals(0.2, stats.zeroRatio, 0.0)
        assertEquals(expectedRms, stats.rms, 0.000001)
        assertEquals(20 * log10(expectedRms / 32768), stats.rmsDbfs, 0.000001)
        assertTrue(samples.contentEquals(original))
        assertNull(window.take())
    }

    @Test
    fun silentWindowIsMeasuredAndResetsEveryAccumulator() {
        val window = Pcm16WindowStats(4)
        assertNull(window.observe(shortArrayOf(Short.MIN_VALUE, 0)))
        val first = checkNotNull(window.observe(shortArrayOf(Short.MAX_VALUE, 0)))
        assertEquals(2L, first.fullScaleSamples)
        val second = checkNotNull(window.observe(ShortArray(4)))
        assertEquals(4L, second.samples)
        assertEquals(0, second.peak)
        assertEquals(0L, second.fullScaleSamples)
        assertEquals(0.0, second.rms, 0.0)
        assertEquals(Double.NEGATIVE_INFINITY, second.rmsDbfs, 0.0)
        assertEquals(1.0, second.zeroRatio, 0.0)
        assertTrue(second.summary().contains("rmsDbfs=-Infinity"))
    }

    @Test
    fun fullScaleFiveSecondStereoWindowDoesNotOverflow() {
        val window = Pcm16WindowStats(480_000)
        val chunk = ShortArray(960) { Short.MIN_VALUE }
        repeat(499) { assertNull(window.observe(chunk)) }
        val stats = checkNotNull(window.observe(chunk))
        assertEquals(480_000L, stats.samples)
        assertEquals(32768.0, stats.rms, 0.0)
        assertEquals(0.0, stats.rmsDbfs, 0.0)
        assertEquals(480_000L, stats.fullScaleSamples)
        assertEquals(1.0, stats.fullScaleRatio, 0.0)
        assertEquals(0.0, stats.zeroRatio, 0.0)
    }

    @Test
    fun partialWindowReportsOnlyReceivedSamplesAndPreservesRareClippingPrecision() {
        val window = Pcm16WindowStats(480_000)
        assertNull(window.observe(ShortArray(96_000) { if (it == 0) Short.MAX_VALUE else 1 }))
        val stats = checkNotNull(window.take())
        assertEquals(96_000L, stats.samples)
        assertEquals(1L, stats.fullScaleSamples)
        assertEquals(1.0 / 96_000, stats.fullScaleRatio, 0.0)
        assertTrue(stats.summary().contains("fullScaleRatio=0.00001042"))
        assertNull(window.take())
    }
}
