package io.github.cfraz89.slipstream

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.github.cfraz89.slipstream.aa.AaControls
import io.github.cfraz89.slipstream.aa.AaInputs
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class InputAliasReviewTest {
    private val handler = Handler(Looper.getMainLooper())
    private val events = mutableListOf<Pair<Action, Boolean>>()
    private val edges = ActionEdges { action, down -> events += action to down }

    @Test fun mercedesSwipeMustNotReleaseHeldPhysicalUp() {
        val presses = Presses(handler) { action, down -> events += action to down }
        presses.press(Scheme.MERCEDES, Input.UP, true)
        presses.press(Scheme.MERCEDES, Input.SWIPE_UP, true)
        presses.press(Scheme.MERCEDES, Input.SWIPE_UP, false)
        assertEquals(listOf(Action.UP to true, Action.UP to true), events)
        presses.press(Scheme.MERCEDES, Input.UP, false)
        assertEquals(listOf(Action.UP to true, Action.UP to true, Action.UP to false), events)
    }

    @Test fun independentRemotesShareHeldOutputsButKeepDownRepeats() {
        val physical = Presses(handler, edges)
        val copied = Presses(handler, edges)
        val remote = Presses(handler, edges)
        physical.press(Scheme.DPAD, Input.UP, true)
        copied.press(Scheme.DPAD, Input.UP, true)
        remote.press(Scheme.DPAD, Input.UP, true)
        copied.press(Scheme.DPAD, Input.UP, false)
        physical.press(Scheme.DPAD, Input.UP, true) // direct repeat must not acquire a second hold
        remote.reset(releaseHeld = true)
        assertEquals(List(4) { Action.UP to true }, events)
        physical.press(Scheme.DPAD, Input.UP, false)
        assertEquals(List(4) { Action.UP to true } + (Action.UP to false), events)
    }

    @Test fun decodedGestureTapCannotReleaseAnotherInputHoldingItsAction() {
        val presses = Presses(handler, edges)
        val scheme = Scheme.Custom("alias", "alias", mapOf(Input.UP to Action.UP, Input.SELECT to Action.UP),
            longPress = mapOf(Input.SELECT to Action.VOICE))
        presses.press(scheme, Input.UP, true)
        presses.press(scheme, Input.SELECT, true)
        presses.press(scheme, Input.SELECT, false)
        assertEquals(listOf(Action.UP to true, Action.UP to true), events)
        presses.press(scheme, Input.UP, false)
        assertEquals(listOf(Action.UP to true, Action.UP to true, Action.UP to false), events)
    }

    @Test fun aaNonRotaryAliasesShareWireCodeAcrossRemoteAndPhysical() {
        val wire = mutableListOf<Pair<Int, Boolean>>()
        val mode = AaControls.TOUCH
        val outputs = ActionEdges(key = { AaInputs.keyCode(mode, it) ?: it }) { action, down ->
            AaInputs.report(mode, action, down)?.keyEvent?.keysList?.forEach { key -> wire += key.keycode to key.down }
        }
        val physical = Presses(handler, outputs)
        val remote = Presses(handler, outputs)
        physical.press(Scheme.MERCEDES, Input.DIAL_RIGHT, true)
        remote.press(Scheme.DPAD, Input.DOWN, true)
        physical.press(Scheme.MERCEDES, Input.DIAL_RIGHT, false)
        remote.press(Scheme.DPAD, Input.DOWN, false)
        assertEquals(listOf(
            KeyEvent.KEYCODE_DPAD_DOWN to true, KeyEvent.KEYCODE_DPAD_DOWN to true, KeyEvent.KEYCODE_DPAD_DOWN to false,
        ), wire)
    }

    @Test fun aaNativeRotaryDetentsRemainIndependentOfHeldArrowAndEachOther() {
        val wire = mutableListOf<String>()
        val mode = AaControls.ROTARY
        val outputs = ActionEdges(key = { AaInputs.keyCode(mode, it) ?: it }) { action, down ->
            AaInputs.report(mode, action, down)?.let { report ->
                report.keyEvent.keysList.forEach { key -> wire += "key=${key.keycode}:${key.down}" }
                report.relativeEvent.dataList.forEach { delta -> wire += "delta=${delta.delta}" }
            }
        }
        val physical = Presses(handler, outputs)
        val remote = Presses(handler, outputs)
        physical.press(Scheme.MERCEDES, Input.DOWN, true)
        repeat(2) {
            remote.press(Scheme.MERCEDES, Input.DIAL_RIGHT, true)
            remote.press(Scheme.MERCEDES, Input.DIAL_RIGHT, false)
        }
        physical.press(Scheme.MERCEDES, Input.DOWN, false)
        assertEquals(listOf("key=20:true", "delta=1", "delta=1", "key=20:false"), wire)
    }
}
