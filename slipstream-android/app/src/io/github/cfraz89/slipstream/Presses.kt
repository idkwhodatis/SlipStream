package io.github.cfraz89.slipstream

import android.os.Handler

/**
 * Distinguishes single, double and long presses for inputs that map them; a single press then waits
 * [DOUBLE_MS], or for another input, and fires as a tap. Other inputs pass through as held. Runs on [handler]'s thread.
 */
class Presses internal constructor(private val handler: Handler, private val output: (Action) -> ActionEdges) {
    internal constructor(handler: Handler, output: ActionEdges) : this(handler, { output })
    constructor(handler: Handler, perform: (Action, Boolean) -> Unit) : this(handler, ActionEdges(emit = perform))

    private companion object {
        const val DOUBLE_MS = 300L
        const val LONG_MS = 600L
    }

    private class Held(val scheme: Scheme, val input: Input) {
        val action = scheme.action(input)
        val double = scheme.doublePress[input].takeUnless { input in Input.PULSES }
        val hold = scheme.longPress[input].takeUnless { input in Input.PULSES }
        val direct = double == null && hold == null
        var consumed = false
        var timer: Runnable? = null
    }

    private class Single(val scheme: Scheme, val action: Action) {
        lateinit var timer: Runnable
    }

    /** Each held input owns its long timer and release, even across a scheme change. */
    private val pressed = LinkedHashMap<Input, Held>()
    /** Overlapping presses may both be released while awaiting a second press. */
    private val pending = LinkedHashMap<Input, Single>()

    /** A release takes the scheme its press had over [current]. */
    fun press(current: Scheme, input: Input, down: Boolean) {
        if (down) start(current, input) else release(input)
    }

    private fun start(current: Scheme, input: Input) {
        pressed[input]?.let {
            // Keep direct repeat edges, but don't restart an in-flight gesture or change its scheme.
            if (it.direct) output(it.action).press(it, it.action, true)
            return
        }
        val state = Held(current, input)
        val again = pending[input]?.takeIf { it.scheme == current && state.double != null }
        // Preserve past input ordering without merging two distinct schemes' gestures.
        for (single in pending.values.toList()) {
            if (single !== again) {
                handler.removeCallbacks(single.timer)
                single.timer.run()
            }
        }
        pressed[input] = state
        when {
            state.direct -> output(state.action).press(state, state.action, true)
            again != null -> {
                handler.removeCallbacks(again.timer)
                pending.remove(input)
                state.consumed = true
                state.double?.let(::tap)
            }
            else -> state.hold?.let { hold ->
                state.timer = Runnable {
                    if (pressed[input] === state) {
                        state.timer = null
                        state.consumed = true
                        tap(hold)
                    }
                }.also { handler.postDelayed(it, LONG_MS) }
            }
        }
    }

    private fun release(input: Input) {
        val state = pressed.remove(input) ?: return
        state.timer?.let(handler::removeCallbacks)
        when {
            state.direct -> output(state.action).press(state, state.action, false)
            state.consumed -> Unit
            state.double == null -> tap(state.action)
            else -> {
                val single = Single(state.scheme, state.action)
                single.timer = Runnable {
                    if (pending[input] === single) {
                        pending.remove(input)
                        tap(single.action)
                    }
                }
                pending[input] = single
                handler.postDelayed(single.timer, DOUBLE_MS)
            }
        }
    }

    /** Cancel unfinished gestures, optionally releasing direct presses on the still-active receiver. */
    fun reset(releaseHeld: Boolean = false) {
        val held = pressed.values.toList()
        held.forEach { it.timer?.let(handler::removeCallbacks) }
        pending.values.forEach { handler.removeCallbacks(it.timer) }
        pressed.clear()
        pending.clear()
        held.filter { it.direct }.forEach { output(it.action).retire(it, it.action, releaseHeld) }
    }

    private fun tap(action: Action) {
        val owner = Any()
        val edges = output(action)
        edges.press(owner, action, true)
        edges.press(owner, action, false)
    }
}
