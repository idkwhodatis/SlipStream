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
    private enum class Source { PHYSICAL, COPIED, REMOTE }
    private data class RawOwner(val source: Source, val code: Int)

    /** One handler-owned set of gestures per display, including independent remote inputs. */
    private class Inputs(val run: Dash.Run, val context: Context) {
        private val edges = ActionEdges(key = { if (it == Action.LEGACY_NAVBAR) Action.DASH else it }) { action, down ->
            perform(this, action, down)
        }
        private val phoneDash = ActionEdges { _, down -> if (Dash.owns(run) && down) PhoneDash.open() }
        val keys = Presses(handler, edges)
        val copied = Presses(handler, edges)
        val remote = Presses(handler, { if (it == Action.DASH) phoneDash else edges })
        // In apps, both navigation steps are the same Android key with different
        // modifiers. Keep their common TAB down until both logical directions release.
        val tabs = ActionEdges(key = { KeyEvent.KEYCODE_TAB }) { action, down ->
            val meta = if (action == Action.PREVIOUS) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
            DeviceDisplay.inject(KeyEvent.KEYCODE_TAB, down, meta, run.display)
        }
        private val raw = KeyEdges<Int> { code, down ->
            DeviceDisplay.key(context, code, down, run.display)
        }
        val destinations = mutableMapOf<Action, Boolean>()
        var selectRelease: Runnable? = null

        fun raw(source: Source, code: Int, down: Boolean) {
            val owner = RawOwner(source, code)
            // A custom mapping may share the keycode of an otherwise unmapped raw button.
            val alias = Action.entries.firstOrNull { it.key == code }
            when {
                code == KeyEvent.KEYCODE_TAB -> tabs.press(owner, Action.NEXT, down)
                alias != null -> edges.press(owner, alias, down)
                else -> raw.press(owner, code, down)
            }
        }

        fun reset() {
            keys.reset()
            copied.reset()
            remote.reset()
            destinations.clear()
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

    fun key(context: Context, code: Int, down: Boolean, current: () -> Boolean = { true }) = onInput(context, code, down, Source.PHYSICAL, current) { state, input ->
        if (down) pressed = Pressed(input)
        press(state, state.keys, input, down)
    }

    /** The phone remote's copy of the device's, a tap where that's all the device sends. */
    fun copied(context: Context, code: Int, down: Boolean) = onInput(context, code, down, Source.COPIED) { state, input ->
        if (Schemes.active(state.context).type.canHold(input)) press(state, state.copied, input, down)
        else if (down) for (tap in listOf(true, false)) press(state, state.copied, input, tap)
    }

    private fun press(state: Inputs, presses: Presses, input: Input, down: Boolean) {
        val controls = Schemes.active(state.context)
        presses.press(if (Dash.isOpen) controls.dash else Modes.current(state.context, controls, Dash.front), input, down)
    }

    private val remoteControls get() = Controls(SwitchgearType.any, listOf(Scheme.DPAD), sideMenus = HomeDash.landscape)

    /** The phone remote's, always [Scheme.DPAD]. */
    fun remote(context: Context, code: Int, down: Boolean) = onInput(context, code, down, Source.REMOTE) { state, input ->
        val controls = remoteControls
        val mode = controls.default
        state.remote.press(if (Dash.isOpen && !mode.opensDash(input)) controls.dash else mode, input, down)
    }

    private fun onInput(
        context: Context, code: Int, down: Boolean, source: Source, current: () -> Boolean = { true }, use: (Inputs, Input) -> Unit,
    ) {
        if (!current()) return
        val run = Dash.owner ?: return
        handler.post {
            if (!current() || !Dash.owns(run)) return@post
            val state = inputs?.takeIf { it.run === run } ?: Inputs(run, context.applicationContext).also {
                inputs?.reset()
                inputs = it
                pressed = null
            }
            Input.of(code)?.let { use(state, it) } ?: state.raw(source, code, down)
        }
    }

    private fun perform(state: Inputs, action: Action, down: Boolean) {
        val run = state.run
        if (!Dash.owns(run)) return
        val context = state.context
        val display = run.display
        val dashAction = if (action == Action.LEGACY_NAVBAR) Action.DASH else action
        // A logical hold keeps its destination until its last owner releases it. A
        // newly opened dash cannot steal the release of a key injected into an app.
        val claimed = if (down) {
            val existing = state.destinations[dashAction]
            if (existing == null) Dash.claims(context, dashAction, true, run).also { state.destinations[dashAction] = it }
            else existing.also { if (it) Dash.claims(context, dashAction, true, run) }
        } else state.destinations.remove(dashAction)?.also { if (it) Dash.claims(context, dashAction, false, run) } ?: false
        if (claimed) return
        when (action) {
            // Tab reaches everything in order, wrapping; arrows only reach neighbours.
            Action.NEXT, Action.PREVIOUS -> state.tabs.press(action, action, down)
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
