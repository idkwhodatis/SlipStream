package io.github.cfraz89.slipstream

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.junit.runner.RunWith
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UpstreamReviewProbeTest {
    private val performed = mutableListOf<Pair<Action, Boolean>>()
    private val presses = Presses(Handler(Looper.getMainLooper())) { action, down -> performed += action to down }
    private fun after(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun tap(action: Action) = listOf(action to true, action to false)

    @Test fun switchingAppsBetweenTapsMustNotFireNewAppsDoubleAction() {
        val a = Scheme.Custom("a", "A", mapOf(Input.SELECT to Action.SELECT), doublePress = mapOf(Input.SELECT to Action.BACK))
        val b = Scheme.Custom("b", "B", mapOf(Input.SELECT to Action.UP), doublePress = mapOf(Input.SELECT to Action.DASH))
        presses.press(a, Input.SELECT, true)
        presses.press(a, Input.SELECT, false)
        after(100)
        presses.press(b, Input.SELECT, true)
        presses.press(b, Input.SELECT, false)
        after(1000)
        assertEquals(tap(Action.SELECT) + tap(Action.UP), performed)
    }

    @Test fun simultaneousHoldableButtonsMustNotCancelEachOther() {
        val a = Scheme.Custom("a", "A", mapOf(Input.SELECT to Action.SELECT, Input.BACK to Action.BACK),
            longPress = mapOf(Input.SELECT to Action.DASH, Input.BACK to Action.VOICE))
        presses.press(a, Input.SELECT, true)
        after(100)
        presses.press(a, Input.BACK, true)
        after(100)
        presses.press(a, Input.SELECT, false)
        after(700)
        presses.press(a, Input.BACK, false)
        assertEquals(tap(Action.SELECT) + tap(Action.VOICE), performed)
    }

    @Test fun deletingAaCustomizationRestoresExplicitMercedesBase() {
        val app = RuntimeEnvironment.getApplication()
        val address = "AA:BB:CC:42:00:06"
        Schemes.identified(app, DeviceIdentity("AutoKit", "AutoKit", "FA85", null, address = address))
        // Explicit saved preset exists even if the detected type's stock schemes do not list it.
        Schemes.setOrder(app, address, listOf(Scheme.MERCEDES) + Schemes.controls(app, address).schemes)
        assertEquals(Scheme.MERCEDES.id, Schemes.aaScheme(app, address).id)
        Schemes.setAaPreset(app, address, io.github.cfraz89.slipstream.aa.AaControls.ROTARY, io.github.cfraz89.slipstream.aa.AaVehicleType.CAR)
        val custom = Schemes.aaScheme(app, address) as Scheme.Custom
        assertEquals(Scheme.MERCEDES.id, custom.base)
        Schemes.delete(app, custom)
        assertEquals(Scheme.MERCEDES.id, Schemes.aaScheme(app, address).id)
    }

    @Test fun overlappingDoubleCandidatesRetainBothSingles() {
        val a = Scheme.Custom("a", "A", mapOf(Input.SELECT to Action.SELECT, Input.BACK to Action.BACK),
            doublePress = mapOf(Input.SELECT to Action.DASH, Input.BACK to Action.VOICE))
        presses.press(a, Input.SELECT, true)
        presses.press(a, Input.BACK, true)
        presses.press(a, Input.SELECT, false)
        presses.press(a, Input.BACK, false)
        after(1000)
        assertEquals(tap(Action.SELECT) + tap(Action.BACK), performed)
    }

    @Test fun resetCancelsPendingSinglesAndLongsWithoutLateRelease() {
        val a = Scheme.Custom("a", "A", mapOf(Input.SELECT to Action.SELECT, Input.BACK to Action.BACK),
            doublePress = mapOf(Input.SELECT to Action.DASH), longPress = mapOf(Input.BACK to Action.VOICE))
        presses.press(a, Input.BACK, true)
        presses.press(a, Input.SELECT, true)
        presses.press(a, Input.SELECT, false)
        presses.reset()
        after(1000)
        presses.press(a, Input.BACK, false)
        assertEquals(emptyList<Pair<Action, Boolean>>(), performed)
    }

    @Test fun resetCanReleaseDirectHeldEdgesOnlyOnce() {
        presses.press(Scheme.DPAD, Input.UP, true)
        presses.reset(releaseHeld = true)
        presses.press(Scheme.DPAD, Input.UP, false)
        assertEquals(tap(Action.UP), performed)
    }
}
