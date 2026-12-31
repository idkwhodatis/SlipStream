package io.github.cfraz89.slipstream.aa

import android.app.Application
import android.os.Looper
import io.github.cfraz89.slipstream.DevicePrefs
import io.github.cfraz89.slipstream.Devices
import io.github.cfraz89.slipstream.Profiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AaResolutionPrefsTest {
    @Test
    fun viewportFollowsOneDeviceUntilSettingsClose() {
        val context = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:dd:ee:01"
        Devices.streamed(context, address, "Display", 1920, 720)
        var screen: Pair<Int, Int>? = null
        val stop = Devices.observeScreen(context, address.uppercase()) { screen = it }
        assertEquals(1920 to 720, screen)
        Devices.streamed(context, "aa:bb:cc:dd:ee:02", "Other", 800, 480)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1920 to 720, screen)
        Devices.streamed(context, address, "Display", 1280, 480)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1280 to 480, screen)
        stop()
        Devices.streamed(context, address, "Display", 1920, 720)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1280 to 480, screen)
    }

    @Test
    fun invalidStoredViewportDoesNotLoseOtherDevicesOrReplaceAValidScreen() {
        val context = RuntimeEnvironment.getApplication()
        val stored = """{"A":{"width":0,"height":480},"B":{"width":"bad","height":480},"C":{"width":1280,"height":720}}"""
        Profiles.global(context).edit().putString("devices", stored).commit()
        Devices.streamed(context, "C", "Display", 800, -1)
        val devices = Devices.all(context).associateBy { it.address }
        assertNull(devices.getValue("A").screen)
        assertNull(devices.getValue("B").screen)
        assertEquals(1280 to 720, devices.getValue("C").screen)
    }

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
