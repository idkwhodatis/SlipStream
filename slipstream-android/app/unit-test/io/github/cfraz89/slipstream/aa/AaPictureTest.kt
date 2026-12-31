package io.github.cfraz89.slipstream.aa

import io.github.cfraz89.slipstream.ScreenStream.Companion.DENSITY
import io.github.cfraz89.slipstream.aa.proto.Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType as CodecResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaPictureTest {
    private val bike = AaPicture.of(800, 1056, AaResolution.HD)

    @Test
    fun wideAutoKitUsesTheEntireDisplayWithoutUpscaling() {
        val picture = AaPicture.of(1920, 720)
        assertEquals(AaPicture(1920, 1080, 1920, 720, 1920), picture)
        val g = AaGeometry(picture, picture.density(DENSITY))
        assertEquals(CodecResolution._1920x1080, g.resolution)
        assertEquals(0, g.marginWidth)
        assertEquals(360, g.marginHeight)
        assertEquals(200, g.density)
        assertEquals(960, picture.touchX(960f, 1920))
        assertEquals(360, picture.touchY(360f, 720))
        assertEquals(0, picture.touchX(-1f, 1920))
        assertEquals(719, picture.touchY(720f, 720))
    }

    @Test
    fun manualChoicesOverrideTheViewportAndKeepContentCoordinates() {
        val hd = AaPicture.of(1920, 720, AaResolution.HD)
        assertEquals(AaPicture(1280, 720, 1280, 480, 1920), hd)
        assertEquals(640, hd.touchX(960f, 1920))
        assertEquals(240, hd.touchY(360f, 720))
        assertEquals(CodecResolution._1280x720, hd.codecResolution)
        val forced = AaPicture.of(1280, 720, AaResolution.FULL_HD)
        assertEquals(CodecResolution._1920x1080, forced.codecResolution)
        assertEquals(1920, forced.width)
        assertEquals(1080, forced.height)
        assertEquals(960, forced.touchX(640f, 1280))
        assertEquals(540, forced.touchY(360f, 720))
        assertEquals(1919, forced.touchX(1280f, 1280))
        assertEquals(1079, forced.touchY(720f, 720))
    }

    @Test
    fun autoUsesTheInsetViewportForFrameAndTouch() {
        val wide = AaPicture.of(1280, 480)
        assertEquals(AaPicture(1280, 720, 1280, 480, 1280), wide)
        assertEquals(240, AaGeometry(wide, wide.density(DENSITY)).marginHeight)
        assertEquals(0, wide.touchY(0f, 480))
        assertEquals(479, wide.touchY(479f, 480))

        val portrait = AaPicture.of(800, 1056)
        assertEquals(AaPicture(1080, 1920, 1080, 1426, 800), portrait)
        assertEquals(540, portrait.touchX(400f, 800))
        assertEquals(713, portrait.touchY(528f, 1056))
        assertEquals(1425, portrait.touchY(1056f, 1056))
        assertTrue(portrait.hasKeyboard(DENSITY))
    }

    @Test
    fun autoFitsBothAxesInEitherOrientationAndCapsAtFullHd() {
        assertEquals(CodecResolution._1280x720, AaPicture.of(1280, 720).codecResolution)
        assertEquals(CodecResolution._1920x1080, AaPicture.of(1280, 800).codecResolution)
        assertEquals(CodecResolution._720x1280, AaPicture.of(720, 1280).codecResolution)
        assertEquals(CodecResolution._1080x1920, AaPicture.of(800, 1280).codecResolution)
        assertEquals(AaPicture(1920, 1080, 1920, 1080, 3840), AaPicture.of(3840, 2160))
        assertEquals(CodecResolution._720x1280, AaPicture.of(1080, 1920, AaResolution.HD).codecResolution)
        assertEquals(CodecResolution._1080x1920, AaPicture.of(600, 800, AaResolution.FULL_HD).codecResolution)
    }

    @Test
    fun unknownSettingUsesAutoAndOddSizesHaveSymmetricMargins() {
        assertEquals(AaResolution.AUTO, AaResolution.fromPreference(null))
        assertEquals(AaResolution.AUTO, AaResolution.fromPreference("unknown"))
        for (option in AaResolution.entries) {
            assertEquals(option, AaResolution.fromPreference(option.name))
            val g = AaGeometry(AaPicture.of(1365, 739, option), DENSITY)
            assertEquals(0, g.marginWidth % 2)
            assertEquals(0, g.marginHeight % 2)
        }
    }

    @Test
    fun aPictureFillsTheFrameInTheViewsShape() {
        assertEquals(AaPicture(720, 1280, 720, 950, 800), bike)
        assertEquals(AaPicture(1280, 720, 1200, 720, 800), AaPicture.of(800, 480))
    }

    @Test
    fun scaleOneHasAKeyboardOnAnyScreen() {
        for ((width, height) in listOf(800 to 1056, 800 to 480, 1024 to 600, 1920 to 720, 600 to 1024, 480 to 480)) {
            assertTrue("${width}x$height", AaPicture.of(width, height).hasKeyboard(DENSITY))
        }
    }

    @Test
    fun theBikeKeepsItsKeyboardUpToScaleOne() {
        assertEquals(150, bike.density(DENSITY))
        assertTrue(bike.hasKeyboard(DENSITY * 75 / 100))
        assertFalse(bike.hasKeyboard(DENSITY * 125 / 100))
    }

    @Test
    fun aLargeScreenHasRoomToScaleUp() {
        val large = AaPicture.of(1920, 1080, AaResolution.HD)
        assertEquals(133, large.density(DENSITY))
        assertTrue(large.hasKeyboard(DENSITY * 150 / 100))
        assertFalse(large.hasKeyboard(DENSITY * 200 / 100))
    }
}
