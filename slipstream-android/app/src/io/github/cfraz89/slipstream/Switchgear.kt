package io.github.cfraz89.slipstream

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.cfraz89.slipstream.launcher.HomeDash
import io.github.cfraz89.slipstream.launcher.PhoneDash

/** Switchgear keys in Slipstream mode, through the device's mode. */
object Switchgear {
    /** The device releases select within a few ms, too fast for the press to show. */
    private const val SELECT_HOLD_MS = 150L

    class Pressed(val input: Input)

    /** The last input to go down, for settings to light; a new object each press. */
    var pressed by shared { mutableStateOf<Pressed?>(null) }
        private set

    /** Serialises keys from the core's threads. */
    private val handler = Handler(HandlerThread("slipstream-switchgear").apply { start() }.looper)
    /** One handler-owned set of gestures per display, including independent remote inputs. */
    private class Inputs(val run: Dash.Run, val context: Context) {
        val keys = Presses(handler) { action, down -> perform(this, action, down) }
        val copied = Presses(handler) { action, down -> perform(this, action, down) }
        val remote = Presses(handler) { action, down ->
            if (Dash.owns(run)) {
                if (action != Action.DASH) perform(this, action, down) else if (down) PhoneDash.open()
            }
        }
        var selectRelease: Runnable? = null

        fun reset() {
            keys.reset()
            copied.reset()
            remote.reset()
            selectRelease?.let(handler::removeCallbacks)
            selectRelease = null
            // The server releases already-injected keys when it retires this attachment.
        }
    }

    private var inputs: Inputs? = null

    internal fun retired(run: Dash.Run) {
        handler.post {
            if (inputs?.run === run) {
                inputs?.reset()
                inputs = null
                pressed = null
            }
        }
    }

    fun key(context: Context, code: Int, down: Boolean, current: () -> Boolean = { true }) = onInput(context, code, down, current) { state, input ->
        if (down) pressed = Pressed(input)
        press(state, state.keys, input, down)
    }

    /** The phone remote's copy of the device's, a tap where that's all the device sends. */
    fun copied(context: Context, code: Int, down: Boolean) = onInput(context, code, down) { state, input ->
        if (Schemes.active(state.context).type.canHold(input)) press(state, state.copied, input, down)
        else if (down) for (tap in listOf(true, false)) press(state, state.copied, input, tap)
    }

    private fun press(state: Inputs, presses: Presses, input: Input, down: Boolean) {
        val controls = Schemes.active(state.context)
        presses.press(if (Dash.isOpen) controls.dash else Modes.current(state.context, controls, Dash.front), input, down)
    }

    private val remoteControls get() = Controls(SwitchgearType.any, listOf(Scheme.DPAD), sideMenus = HomeDash.landscape)

    /** The phone remote's, always [Scheme.DPAD]. */
    fun remote(context: Context, code: Int, down: Boolean) = onInput(context, code, down) { state, input ->
        val controls = remoteControls
        val mode = controls.default
        state.remote.press(if (Dash.isOpen && !mode.opensDash(input)) controls.dash else mode, input, down)
    }

    private fun onInput(context: Context, code: Int, down: Boolean, current: () -> Boolean = { true }, use: (Inputs, Input) -> Unit) {
        if (!current()) return
        val run = Dash.owner ?: return
        handler.post {
            if (!current() || !Dash.owns(run)) return@post
            val state = inputs?.takeIf { it.run === run } ?: Inputs(run, context.applicationContext).also {
                inputs?.reset()
                inputs = it
                pressed = null
            }
            Input.of(code)?.let { use(state, it) } ?: DeviceDisplay.key(state.context, code, down, run.display)
        }
    }

    private fun perform(state: Inputs, action: Action, down: Boolean) {
        val run = state.run
        if (!Dash.owns(run)) return
        val context = state.context
        val display = run.display
        if (Dash.claims(context, if (action == Action.LEGACY_NAVBAR) Action.DASH else action, down, run)) return
        when (action) {
            // Tab reaches everything in order, wrapping; arrows only reach neighbours.
            Action.NEXT -> DeviceDisplay.inject(KeyEvent.KEYCODE_TAB, down, 0, display)
            Action.PREVIOUS -> DeviceDisplay.inject(
                KeyEvent.KEYCODE_TAB, down, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON, display,
            )
            Action.SELECT -> select(state, down)
            Action.BACK -> {
                if (down) ScreenStream.current?.cue(true)
                DeviceDisplay.key(context, KeyEvent.KEYCODE_BACK, down, display)
            }
            else -> action.key?.let { DeviceDisplay.key(context, it, down, display) }
        }
    }

    /** Sent on release, held [SELECT_HOLD_MS]. */
    private fun select(state: Inputs, down: Boolean) {
        if (down || !Dash.owns(state.run)) return
        ScreenStream.current?.cue(false)
        val display = state.run.display
        state.selectRelease?.let { old ->
            handler.removeCallbacks(old)
            old.run()
        }
        DeviceDisplay.key(state.context, KeyEvent.KEYCODE_DPAD_CENTER, true, display)
        state.selectRelease = Runnable {
            state.selectRelease = null
            if (Dash.owns(state.run)) DeviceDisplay.key(state.context, KeyEvent.KEYCODE_DPAD_CENTER, false, display)
        }.also { handler.postDelayed(it, SELECT_HOLD_MS) }
    }
}
