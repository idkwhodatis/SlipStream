package io.github.cfraz89.slipstream.aa

/** One open display. Socket retries share its geometry, a reopened display gets a new owner. */
internal class AaProjection(
    private val width: Int,
    private val height: Int,
    choice: AaResolution,
    density: Int,
    val controls: AaControls = AaControls.TOUCH,
    navigationPad: Pair<Int, Int>? = null,
    val vehicleType: AaVehicleType = AaVehicleType.MOTORCYCLE,
    private val openInput: (Int) -> Long = { 0L },
) {
    val geometry = AaPicture.of(width, height, choice).let { AaGeometry(it, it.density(density), navigationPad) }
    @Volatile var session: AaSession? = null
    private var cancelled = false
    val startup = AaStartup()
    val redial = AaRedial()

    fun needsResolution(choice: AaResolution) = geometry.picture != AaPicture.of(width, height, choice)

    /** Serialize publishing dial results with cancellation, without holding a lock during connect. */
    @Synchronized
    fun whileOpen(publish: () -> Unit): Boolean {
        if (cancelled) return false
        publish()
        return true
    }

    @Synchronized
    fun openVehicleMic(id: Int): Long = if (cancelled) 0L else openInput(id)

    @Synchronized
    fun cancel() {
        cancelled = true
    }
}

/** Keep the version exchange alive while Android Auto may be waiting for approval. */
internal class AaStartup {
    enum class Action { WAIT, CHECK_PHONE, REDIAL, CHECK_SERVER }

    private var retried = false
    private var prompted = false
    private var lastBlockedMs = 0L

    fun connected() {
        prompted = false
        lastBlockedMs = 0L
    }

    fun reset() {
        retried = false
        connected()
    }

    fun silence(ms: Long, blocked: Boolean): Action {
        if (blocked) lastBlockedMs = ms
        if (ms < 12_000L) return Action.WAIT
        if (!prompted) {
            prompted = true
            return if (retried && !blocked) Action.CHECK_SERVER else Action.CHECK_PHONE
        }
        if (retried || ms - lastBlockedMs < 30_000L) return Action.WAIT
        retried = true
        return Action.REDIAL
    }
}

/** Accepted sockets that close repeatedly are distinct from an absent server or an approval prompt. */
internal class AaRedial {
    private var failures = 0
    @Volatile var due = 0L
        private set

    fun ended(now: Long, stable: Boolean, jitterMs: Long) {
        if (stable) failures = 0
        val delay = listOf(2_000L, 5_000L, 12_000L, 24_000L).getOrNull(failures)
        due = if (delay == null) Long.MAX_VALUE else now + delay + jitterMs.coerceIn(0, 500)
        if (delay != null) failures++
    }

    fun resume() {
        failures = 0
        due = 0
    }
}
