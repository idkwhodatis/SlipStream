package io.github.cfraz89.slipstream.aa

import io.github.cfraz89.slipstream.ScreenStream
import io.github.cfraz89.slipstream.aa.proto.Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType as CodecResolution
import kotlin.math.roundToInt

enum class AaResolution(val label: String) {
    AUTO("Auto"), HD("720p"), FULL_HD("1080p");

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/** The part of Android Auto's coded frame that a view of [viewWidth] shows, in frame pixels. */
data class AaPicture(val frameWidth: Int, val frameHeight: Int, val width: Int, val height: Int, val viewWidth: Int) {
    val portrait get() = frameHeight > frameWidth

    val codecResolution get() = when (frameWidth) {
        1280 -> CodecResolution._1280x720
        720 -> CodecResolution._720x1280
        1920 -> CodecResolution._1920x1080
        1080 -> CodecResolution._1080x1920
        else -> error("Unexpected Android Auto frame width $frameWidth")
    }

    fun touchX(x: Float, viewportWidth: Int) = (x * width / viewportWidth).roundToInt().coerceIn(0, width - 1)
    fun touchY(y: Float, viewportHeight: Int) = (y * height / viewportHeight).roundToInt().coerceIn(0, height - 1)

    private val maxDensityWithKeyboard = if (portrait) {
        minOf(width * 160 / MIN_PORTRAIT_WIDTH_DP_WITH_KEYBOARD, height * 160 / MIN_PORTRAIT_HEIGHT_DP_WITH_KEYBOARD)
    } else {
        minOf(width * 160 / MIN_LANDSCAPE_WIDTH_DP_WITH_KEYBOARD, height * 160 / MIN_LANDSCAPE_HEIGHT_DP_WITH_KEYBOARD)
    }

    /** Android Auto's density for [density], the device's. Scale 1 always has a keyboard. */
    fun density(density: Int): Int =
        (minOf(ScreenStream.AA_DENSITY * width / viewWidth, maxDensityWithKeyboard) * density / ScreenStream.DENSITY).coerceAtLeast(1)

    fun hasKeyboard(density: Int) = density(density) <= maxDensityWithKeyboard

    companion object {
        /** Below these, Android Auto won't show a keyboard. Measured on 18.2. */
        private const val MIN_PORTRAIT_WIDTH_DP_WITH_KEYBOARD = 768
        private const val MIN_PORTRAIT_HEIGHT_DP_WITH_KEYBOARD = 1006
        private const val MIN_LANDSCAPE_WIDTH_DP_WITH_KEYBOARD = 800
        private const val MIN_LANDSCAPE_HEIGHT_DP_WITH_KEYBOARD = 432

        /** Split the unused pixels evenly between the two margins. */
        private fun evenPixels(size: Float) = (size / 2).roundToInt().coerceAtLeast(1) * 2

        /** Auto uses the smallest frame covering the usable viewport, up to Full HD. */
        fun of(viewWidth: Int, viewHeight: Int, resolution: AaResolution = AaResolution.AUTO): AaPicture {
            require(viewWidth > 0 && viewHeight > 0)
            val fullHd = when (resolution) {
                AaResolution.AUTO -> maxOf(viewWidth, viewHeight) > 1280 || minOf(viewWidth, viewHeight) > 720
                AaResolution.HD -> false
                AaResolution.FULL_HD -> true
            }
            val longSide = if (fullHd) 1920 else 1280
            val shortSide = if (fullHd) 1080 else 720
            val (frameWidth, frameHeight) = if (viewHeight > viewWidth) shortSide to longSide else longSide to shortSide
            val aspect = viewWidth.toFloat() / viewHeight
            return if (aspect > frameWidth.toFloat() / frameHeight) {
                AaPicture(frameWidth, frameHeight, frameWidth, evenPixels(frameWidth / aspect), viewWidth)
            } else {
                AaPicture(frameWidth, frameHeight, evenPixels(frameHeight * aspect), frameHeight, viewWidth)
            }
        }
    }
}
