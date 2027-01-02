package io.github.cfraz89.slipstream

import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DisplayPowerDiagnosticsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val logs = mutableListOf<String>()
    private val diagnostics = DisplayPowerDiagnostics(context, Handler(Looper.getMainLooper()), 7L, 3L) { logs.add(it) }

    private fun state(state: Int) {
        shadowOf(displays.getDisplay(Display.DEFAULT_DISPLAY)).setState(state)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun sampledStateDistinguishesDozeAndOffWhenBothAreNoninteractive() {
        shadowOf(power).setIsInteractive(false)
        diagnostics.attached()
        state(Display.STATE_DOZE)
        val doze = diagnostics.sample()
        assertEquals(DisplayPowerState.DOZE, doze.state)
        assertEquals(false, doze.interactive)
        state(Display.STATE_DOZE_SUSPEND)
        assertEquals(DisplayPowerState.DOZE_SUSPEND, diagnostics.sample().state)
        diagnostics.attached()
        state(Display.STATE_OFF)
        val off = diagnostics.sample()
        assertEquals(DisplayPowerState.OFF, off.state)
        assertEquals(false, off.interactive)
        assertEquals(7L, off.session)
        assertEquals(3L, off.generation)
        assertEquals(2L, off.attachment)
        assertTrue(off.elapsedRealtimeMs in doze.elapsedRealtimeMs..SystemClock.elapsedRealtime())
        assertTrue(off.toString().contains("defaultDisplayState=OFF interactive=false"))
    }

    @Test
    fun defaultDisplayTransitionsAreLoggedOnceAndRetiredWithTheStream() {
        state(Display.STATE_ON)
        shadowOf(power).setIsInteractive(true)
        diagnostics.attached()
        diagnostics.start()
        diagnostics.start()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("previous=initial session=7 generation=3 attachment=1"))
        assertTrue(logs.single().contains("defaultDisplayState=ON interactive=true"))

        val other = ShadowDisplayManager.addDisplay("w800dp-h480dp")
        shadowOf(displays.getDisplay(other)).setState(Display.STATE_OFF)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, logs.size)

        shadowOf(power).setIsInteractive(false)
        state(Display.STATE_DOZE)
        state(Display.STATE_DOZE)
        state(Display.STATE_OFF)
        assertEquals(3, logs.size)
        assertTrue(logs[1].contains("previous=ON"))
        assertTrue(logs[1].contains("defaultDisplayState=DOZE interactive=false"))
        assertTrue(logs[2].contains("previous=DOZE"))
        assertTrue(logs[2].contains("defaultDisplayState=OFF interactive=false"))

        diagnostics.stop()
        diagnostics.stop()
        state(Display.STATE_ON)
        ShadowDisplayManager.removeDisplay(other)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, logs.size)
    }

    @Test
    fun missingAndUnrecognizedStatesAreExplicitlyUnknown() {
        assertEquals(DisplayPowerState.UNKNOWN, DisplayPowerState.from(null))
        assertEquals(DisplayPowerState.UNKNOWN, DisplayPowerState.from(Display.STATE_UNKNOWN))
        assertEquals(DisplayPowerState.UNKNOWN, DisplayPowerState.from(Int.MAX_VALUE))
        assertEquals(DisplayPowerState.ON_SUSPEND, DisplayPowerState.from(Display.STATE_ON_SUSPEND))
        assertEquals(DisplayPowerState.VR, DisplayPowerState.from(Display.STATE_VR))
    }
}
