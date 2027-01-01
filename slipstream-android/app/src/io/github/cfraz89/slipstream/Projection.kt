package io.github.cfraz89.slipstream

/** One instance per native handle. All transitions run on the service handler. */
internal class Projection {
    enum class Phase { IAP, JOINING, AIRPLAY, ENCODING, RELAYING, STABLE, STOPPING, ENDED }
    enum class End { TRANSPORT, ENCODER, RECONNECT, DISCONNECT }

    @Volatile var phase = Phase.IAP
        private set
    var reason: End? = null
        private set
    val active get() = phase < Phase.STOPPING

    fun advance(next: Phase): Boolean {
        if (!active || next >= Phase.STOPPING || next.ordinal != phase.ordinal + 1) return false
        phase = next
        return true
    }

    fun stop(why: End): Boolean {
        if (phase == Phase.ENDED) return false
        if (why == End.DISCONNECT || active) reason = why
        if (!active) return false
        phase = Phase.STOPPING
        return true
    }

    fun finish(): Boolean {
        if (phase == Phase.ENDED) return false
        phase = Phase.ENDED
        return true
    }
}

/** Repeated explicit Reconnect after a locally reopened screen escalates to the transport. */
internal class ScreenReconnect {
    sealed interface Decision {
        data class Screen(val id: Long) : Decision
        data class Full(val id: Long) : Decision
        data object Busy : Decision
    }

    private var sequence = 0L
    var pending: Long? = null
        private set
    private var lastLocal: Long? = null

    enum class Outcome { DECLINED, LOCAL_READY, FULL_FALLBACK }

    // Native waits STALL (6 s) for the handler to authorize fallback.
    fun effectiveOutcome(outcome: Outcome, receivedAt: Long, now: Long): Outcome =
        if (outcome == Outcome.FULL_FALLBACK && now - receivedAt >= 6_000L) Outcome.DECLINED else outcome

    fun request(now: Long): Decision {
        if (pending != null) return Decision.Busy
        val id = ++sequence
        pending = id
        return if (lastLocal?.let { now - it < 30_000L } == true) Decision.Full(id) else Decision.Screen(id)
    }

    fun finish(id: Long, outcome: Outcome, now: Long): Boolean {
        if (pending != id) return false
        pending = null
        if (outcome == Outcome.LOCAL_READY) lastLocal = now
        return true
    }
}

/** Device-scoped budget survives new RFCOMM sockets and short-lived RECORDs. */
internal class Recovery {
    private val failures = mutableMapOf<String, Int>()
    private val refused = mutableSetOf<String>()

    fun acceptsAction(address: String?, identifier: String?, epoch: Long, target: String?) =
        address != null && address == target && identifier == "$address/$epoch"

    fun blocked(address: String) = address in refused || (failures[address] ?: 0) > 3
    fun recovering(address: String) = address in failures
    fun deny(address: String) { refused.add(address) }

    fun reset(address: String) {
        failures.remove(address)
        refused.remove(address)
    }

    fun retryAfter(address: String, stable: Boolean, jitterMs: Long): Long? {
        if (address in refused) return null
        val count = if (stable) 0 else failures[address] ?: 0
        failures[address] = (count + 1).coerceAtMost(4)
        val delay = listOf(2_000L, 5_000L, 12_000L).getOrNull(count) ?: return null
        return delay + jitterMs.coerceIn(0, 500)
    }
}
