package io.github.cfraz89.slipstream

import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** Counts individual interleaved PCM16 samples; the rails are a clipping indicator, not proof of distortion. */
internal class Pcm16WindowStats(private val windowSamples: Long) {
    init {
        require(windowSamples > 0)
    }

    private var count = 0L
    private var sumSquares = 0L
    private var peak = 0
    private var fullScale = 0L
    private var zeros = 0L

    fun observe(samples: ShortArray): Pcm16Stats? {
        var squares = sumSquares
        var maximum = peak
        var rails = fullScale
        var silent = zeros
        for (sample in samples) {
            val value = sample.toInt()
            maximum = maxOf(maximum, abs(value))
            squares += value * value
            if (value == Short.MIN_VALUE.toInt() || value == Short.MAX_VALUE.toInt()) rails++
            if (value == 0) silent++
        }
        count += samples.size
        sumSquares = squares
        peak = maximum
        fullScale = rails
        zeros = silent
        return if (count >= windowSamples) take() else null
    }

    fun take(): Pcm16Stats? {
        if (count == 0L) return null
        val stats = Pcm16Stats(count, sumSquares, peak, fullScale, zeros)
        count = 0
        sumSquares = 0
        peak = 0
        fullScale = 0
        zeros = 0
        return stats
    }
}

internal data class Pcm16Stats(
    val samples: Long,
    private val sumSquares: Long,
    val peak: Int,
    val fullScaleSamples: Long,
    val zeroSamples: Long,
) {
    val rms: Double get() = sqrt(sumSquares.toDouble() / samples.toDouble())
    val rmsDbfs: Double get() = 20.0 * log10(rms / -Short.MIN_VALUE.toDouble())
    val fullScaleRatio: Double get() = fullScaleSamples.toDouble() / samples.toDouble()
    val zeroRatio: Double get() = zeroSamples.toDouble() / samples.toDouble()

    fun summary(): String = String.format(
        Locale.ROOT,
        "%d PCM samples, peak=%d rms=%.1f rmsDbfs=%.2f fullScaleSamples=%d fullScaleRatio=%.8f zeroSamples=%d zeroRatio=%.8f",
        samples, peak, rms, rmsDbfs, fullScaleSamples, fullScaleRatio, zeroSamples, zeroRatio,
    )
}
