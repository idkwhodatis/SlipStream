package io.github.cfraz89.slipstream

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DisplayPowerState {
    ON, OFF, DOZE, DOZE_SUSPEND, ON_SUSPEND, VR, UNKNOWN;

    companion object {
        fun from(state: Int?) = when (state) {
            Display.STATE_ON -> ON
            Display.STATE_OFF -> OFF
            Display.STATE_DOZE -> DOZE
            Display.STATE_DOZE_SUSPEND -> DOZE_SUSPEND
            Display.STATE_ON_SUSPEND -> ON_SUSPEND
            Display.STATE_VR -> VR
            else -> UNKNOWN
        }
    }
}

/** Tracks the phone's default display, not the virtual display producing the video. */
internal class DisplayPowerDiagnostics(
    context: Context,
    private val handler: Handler,
    private val session: Long,
    private val generation: Long,
    private val log: (String) -> Unit,
) {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val active = AtomicBoolean()
    private var registered = false
    @Volatile private var attachment = 0L
    /** Only on the listener's handler. */
    private var last: DisplayPowerState? = null

    internal data class Sample(
        val state: DisplayPowerState,
        val interactive: Boolean?,
        val elapsedRealtimeMs: Long,
        val session: Long,
        val generation: Long,
        val attachment: Long,
    ) {
        override fun toString() =
            "session=$session generation=$generation attachment=$attachment elapsedRealtimeMs=$elapsedRealtimeMs " +
                "defaultDisplayState=$state interactive=${interactive ?: "unknown"}"
    }

    private fun <T> read(get: () -> T): T? = try {
        get()
    } catch (ignored: RuntimeException) {
        null
    }

    fun sample(): Sample {
        val state = read { displays?.getDisplay(Display.DEFAULT_DISPLAY)?.takeIf { it.isValid }?.state }
        val interactive = read { power?.isInteractive }
        return Sample(DisplayPowerState.from(state), interactive, SystemClock.elapsedRealtime(), session, generation, attachment)
    }

    /** On the session's handler, alongside display open and close. */
    fun attached() { attachment++ }

    private val report = Runnable {
        if (!active.get()) return@Runnable
        val sample = sample()
        if (!active.get() || sample.state == last) return@Runnable
        log("Phone display: previous=${last ?: "initial"} $sample")
        last = sample.state
    }

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = changed(displayId)
        override fun onDisplayChanged(displayId: Int) = changed(displayId)
        override fun onDisplayRemoved(displayId: Int) = changed(displayId)

        private fun changed(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) report.run()
        }
    }

    /** Called on the session's handler; periodically sampled even if callbacks are unavailable. */
    fun start() {
        if (!active.compareAndSet(false, true)) return
        try {
            displays?.registerDisplayListener(listener, handler)
            registered = displays != null
        } catch (ignored: RuntimeException) {
            log("Phone display listener unavailable: session=$session generation=$generation")
        }
        handler.post(report)
    }

    fun stop() {
        if (!active.getAndSet(false)) return
        handler.removeCallbacks(report)
        if (registered) {
            try {
                displays?.unregisterDisplayListener(listener)
            } catch (ignored: RuntimeException) {
                log("Phone display listener could not unregister: session=$session generation=$generation")
            }
            registered = false
        }
    }
}
