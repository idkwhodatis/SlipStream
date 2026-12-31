package io.github.cfraz89.slipstream.aa

import android.app.Application
import io.github.cfraz89.slipstream.DevicePrefs
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AaResolutionPrefsTest {
    @Test
    fun selectionBelongsToOneDeviceAndResetsToAuto() {
        val context = RuntimeEnvironment.getApplication()
        val first = "aa:bb:cc:dd:ee:01"
        val other = "aa:bb:cc:dd:ee:02"
        assertEquals(AaResolution.AUTO, DevicePrefs.aaResolution(context, first))
        DevicePrefs.setAaResolution(context, first, AaResolution.FULL_HD)
        assertEquals(AaResolution.FULL_HD, DevicePrefs.aaResolution(context, first.uppercase()))
        assertEquals(AaResolution.AUTO, DevicePrefs.aaResolution(context, other))
        DevicePrefs.setAaResolution(context, other, AaResolution.HD)
        DevicePrefs.setAaResolution(context, first, AaResolution.AUTO)
        assertEquals(AaResolution.AUTO, DevicePrefs.aaResolution(context, first))
        assertEquals(AaResolution.HD, DevicePrefs.aaResolution(context, other))
    }
}
